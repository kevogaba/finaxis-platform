package com.finaxis.platform.foundation

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers
import com.finaxis.platform.config.NarrowedTablePrivileges
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.ROLE
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What the application role may do to every table in schema `public`, pinned table by table
 * (issue #359, `V42`).
 *
 * The application's pool connects as a login member of the non-owner group role `V42` grants, and
 * every statement here runs on that pool, so `current_user` is the role under test and the
 * privileges read are the ones it actually holds, inherited ones included.
 *
 * A table the migrations create must appear in [EXPECTED]: `ALTER DEFAULT PRIVILEGES` would give a
 * new table full DML silently, so the build fails until whoever adds the table decides what the
 * application may do to it (CLAUDE.md, "Database and identifiers"). The starter-managed tables
 * (JobRunr, the Namastack outbox, Spring Modulith's event publication) are created at start through
 * the application's pool in schema `platform_runtime`, the only schema the application role may
 * create in, so it owns them there; they are matched by prefix, and it owns nothing in `public`.
 * The table inventory reads schema `public` only: the sub-ledger conformance kit creates a scratch
 * schema of its own on the shared database.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ApplicationRolePrivilegesTests(
    private val dsl: DSLContext,
) {
    @Test
    fun `the application connects as an ordinary member of the application role, not the owner`() {
        val me = dsl.fetchValue("SELECT current_user", String::class.java)!!
        assertEquals(SharedTestContainers.APP_LOGIN_ROLE, me)
        assertTrue(
            dsl.fetchValue(
                "SELECT pg_has_role(current_user, ?, 'MEMBER')",
                SharedTestContainers.APP_ROLE,
            ) as Boolean,
            "the login role inherits the group role V42 grants",
        )
        val attributes =
            dsl.fetchOne(
                "SELECT rolsuper, rolbypassrls, rolcreaterole, rolcreatedb FROM pg_roles " +
                    "WHERE rolname = current_user",
            )!!
        attributes.intoArray().forEach { assertFalse(it as Boolean, "no role attribute: $it") }
        val owner = ownerOf("journal_line")
        assertTrue(owner != me, "the application must not own the ledger")
        assertFalse(
            dsl.fetchValue("SELECT pg_has_role(current_user, ?, 'MEMBER')", owner) as Boolean,
            "membership of the owner would make every REVOKE moot",
        )
    }

    @Test
    fun `every owner-created table in public carries exactly its expected privileges`() {
        val owner = ownerOf("journal_line")
        val tables =
            dsl
                .fetch(
                    "SELECT c.relname FROM pg_class c " +
                        "JOIN pg_namespace n ON n.oid = c.relnamespace " +
                        "WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p') " +
                        "AND pg_get_userbyid(c.relowner) = ? ORDER BY 1",
                    owner,
                ).map { it.get(0, String::class.java) }
                .toSet()

        assertEquals(
            EXPECTED.keys,
            tables,
            "every table a migration creates needs an entry in EXPECTED (and every entry a table)",
        )
        val wrong =
            tables.mapNotNull { table ->
                val actual = privilegesOn(table)
                (table to actual).takeIf { actual != EXPECTED.getValue(table) }
            }
        assertEquals(emptyList(), wrong, "tables whose privileges differ from EXPECTED")
    }

    @Test
    fun `the login role is a member of the application role and the test-only replica switch`() {
        // The two memberships and nothing else: a third would be a privilege this suite runs with
        // and production does not. The replica switch is the test suite's alone (no deployment
        // has it) and does not inherit, so it widens nothing until a fixture asks for it.
        val memberships =
            dsl
                .fetch(
                    "SELECT pg_get_userbyid(roleid) AS role, inherit_option, set_option " +
                        "FROM pg_auth_members WHERE member = (SELECT oid FROM pg_roles " +
                        "WHERE rolname = current_user) ORDER BY 1",
                ).associate { row ->
                    row.get("role", String::class.java) to
                        (
                            row.get("inherit_option", Boolean::class.java) to
                                row.get("set_option", Boolean::class.java)
                        )
                }

        assertEquals(
            mapOf(
                SharedTestContainers.APP_ROLE to (true to true),
                SharedTestContainers.REPLICA_SWITCH_ROLE to (false to true),
            ).toSortedMap(),
            memberships.toSortedMap(),
            "the application role (inherited) and the test-only replica switch (SET ROLE only)",
        )
    }

    @Test
    fun `column-level update grants exist on the tables that need them and nowhere else`() {
        assertEquals(COLUMN_ACL_TABLES, tablesWithColumnAcl())
    }

    private fun tablesWithColumnAcl(): Set<String?> {
        // has_column_privilege also answers true for a table-level UPDATE, so the catalogue's own
        // column ACLs are read directly: any other table with one is a grant the table map above
        // cannot see, gl_account's included, whose table-level UPDATE hides a column grant.
        return dsl
            .fetch(
                "SELECT DISTINCT c.relname FROM pg_attribute a " +
                    "JOIN pg_class c ON c.oid = a.attrelid " +
                    "JOIN pg_namespace n ON n.oid = c.relnamespace " +
                    "WHERE n.nspname = 'public' AND a.attnum > 0 AND NOT a.attisdropped " +
                    "AND a.attacl IS NOT NULL ORDER BY 1",
            ).map { it.get(0, String::class.java) }
            .toSet()
    }

    @Test
    fun `append-only tables have no update privilege on any column`() {
        // Table-level UPDATE is absent from EXPECTED for these; this closes the other door, a
        // column-level grant, which a later migration could add without touching the table map.
        // has_column_privilege is true on a table-level grant as well, so an empty set proves both.
        val updatable =
            APPEND_ONLY_TABLES.associateWith { table ->
                dsl
                    .fetch(
                        "SELECT column_name FROM information_schema.columns " +
                            "WHERE table_schema = 'public' AND table_name = ? " +
                            "AND has_column_privilege(current_user, " +
                            "format('public.%I', table_name), column_name, 'UPDATE')",
                        table,
                    ).map { it.get(0, String::class.java) }
            }

        assertEquals(APPEND_ONLY_TABLES.associateWith { emptyList<String>() }, updatable)
    }

    @Test
    fun `the column-grant tables are updatable on their state columns only`() {
        COLUMN_UPDATES.forEach { (table, expected) ->
            val updatable =
                dsl
                    .fetch(
                        "SELECT column_name FROM information_schema.columns " +
                            "WHERE table_schema = 'public' AND table_name = ? " +
                            "AND has_column_privilege(current_user, " +
                            "format('public.%I', table_name), column_name, 'UPDATE')",
                        table,
                    ).map { it.get(0, String::class.java) }
                    .toSet()
            assertEquals(expected, updatable, table)
        }
    }

    @Test
    fun `the application role may create in its own schema and nowhere on the owner's path`() {
        // Anything the application could create in public would sit on the owner's search_path
        // ("$user", public), where an overload beats pg_catalog and runs with the owner's rights
        // when Flyway calls it (CVE-2018-1058). V42 gives it CREATE in platform_runtime only.
        assertEquals(
            mapOf(
                "public" to setOf("USAGE"),
                RUNTIME_SCHEMA to setOf("USAGE", "CREATE"),
            ),
            listOf("public", RUNTIME_SCHEMA).associateWith { schemaPrivileges("current_user", it) },
        )
        assertEquals(
            mapOf("public" to setOf("USAGE"), RUNTIME_SCHEMA to emptySet()),
            listOf("public", RUNTIME_SCHEMA).associateWith { schemaPrivileges("'public'", it) },
            "PUBLIC may create in neither schema, nor use the application's",
        )
        assertEquals(
            ownerOf("journal_line"),
            dsl.fetchValue(
                "SELECT pg_get_userbyid(nspowner) FROM pg_namespace WHERE nspname = ?",
                RUNTIME_SCHEMA,
            ),
            "the schema is the owner's: the application role creates in it, never owns it",
        )
        assertEquals(
            "$RUNTIME_SCHEMA,public",
            dsl.fetchValue("SELECT array_to_string(current_schemas(false), ',')"),
            "the pool's search_path: the starters' schema first, then the application tables",
        )
    }

    @Test
    fun `the application role owns nothing in public and only the starters' tables elsewhere`() {
        val owned =
            dsl
                .fetch(
                    "SELECT n.nspname, c.relname FROM pg_class c " +
                        "JOIN pg_namespace n ON n.oid = c.relnamespace " +
                        "WHERE c.relkind IN ('r', 'p', 'v', 'm', 'S', 'f') " +
                        "AND pg_has_role(current_user, c.relowner, 'MEMBER')",
                ).map { it.get(0, String::class.java) to it.get(1, String::class.java) }
        assertEquals(
            emptyList(),
            owned.filter { (schema, _) -> schema == "public" },
            "the application role owns nothing in public",
        )
        val starters = owned.filter { (schema, _) -> schema == RUNTIME_SCHEMA }.map { it.second }
        STARTER_PREFIXES.forEach { prefix ->
            assertTrue(
                starters.any { it.startsWith(prefix) },
                "the starters create their $prefix* tables in $RUNTIME_SCHEMA: $starters",
            )
        }
        assertEquals(
            emptyList(),
            starters.filterNot { name -> STARTER_PREFIXES.any(name::startsWith) },
            "the application role may own only the starter-managed tables",
        )
    }

    private fun schemaPrivileges(
        role: String,
        schema: String,
    ): Set<String> =
        listOf("USAGE", "CREATE")
            .filter { privilege ->
                dsl.fetchValue(
                    "SELECT has_schema_privilege($role, ?, ?)",
                    schema,
                    privilege,
                ) as Boolean
            }.toSet()

    private fun ownerOf(table: String): String =
        dsl.fetchValue(
            "SELECT tableowner FROM pg_tables WHERE schemaname = 'public' AND tablename = ?",
            table,
        ) as String

    private fun privilegesOn(table: String): Set<String> =
        ALL_PRIVILEGES
            .filter { privilege ->
                dsl.fetchValue(
                    "SELECT has_table_privilege(current_user, format('public.%I', ?), ?)",
                    table,
                    privilege,
                ) as Boolean
            }.toSet()

    private companion object {
        val ALL_PRIVILEGES =
            listOf("SELECT", "INSERT", "UPDATE", "DELETE", "TRUNCATE", "REFERENCES", "TRIGGER")

        val DML = setOf("SELECT", "INSERT", "UPDATE", "DELETE")

        /**
         * Table-level privileges; column-level `UPDATE` grants are in [COLUMN_UPDATES]. The
         * narrowed tables come from [NarrowedTablePrivileges], the list the startup check reads.
         */
        val EXPECTED: Map<String, Set<String>> =
            listOf(
                "accounting_fiscal_period",
                "accounting_fiscal_year",
                "api_idempotency_record",
                "branch",
                "branch_transition_log",
                "business_date",
                "business_date_history",
                "gl_account_daily_balance",
                "identity_dispatch_log",
                "keycloak_identity_link",
                "manual_journal",
                "manual_journal_line",
                "membership_permission",
                "organisation",
                "organisation_initial_administrator_bootstrap",
                "organisation_setting",
                "organisation_transition_log",
                "permission",
                "permission_view_requirement",
                "posting_rule",
                "posting_rule_leg",
                "posting_rule_version",
                "reference_sequence",
                "role",
                "role_permission",
                "role_transition_log",
                "user_account",
                "user_account_transition_log",
                "user_branch_assignment",
                "user_organisation_membership",
                "user_organisation_membership_transition_log",
                "user_role_assignment",
            ).associateWith { DML } +
                NarrowedTablePrivileges.TABLES.mapValues { (_, narrowed) ->
                    narrowed.tablePrivileges
                }

        /**
         * Column-level `UPDATE` grants: the documented column sets, and none on the journal. From
         * the same map `DatabaseApplicationRoleCheck` refuses a wider grant against.
         */
        val COLUMN_UPDATES: Map<String, Set<String>> =
            NarrowedTablePrivileges.TABLES
                .filterValues { it.updatableColumns.isNotEmpty() }
                .mapValues { (_, narrowed) -> narrowed.updatableColumns } +
                mapOf("journal_entry" to emptySet(), "journal_line" to emptySet())

        /** Every table with a column-level grant, written out so that a new one is a decision. */
        val COLUMN_ACL_TABLES: Set<String?> =
            setOf(
                "posting_request",
                "control_account_reconciliation_run",
                "fiscal_period_close_request",
                "exchange_rate",
                "exchange_rate_tolerance",
                "balance_watch_threshold",
                "gl_account_mapping_set",
                "opening_balance_batch",
                "surplus_appropriation",
                "gl_account_classification",
                "chart_template_adoption",
                "regulatory_pack",
                "regulatory_pack_version",
                "tenant_data_key",
                "market_public_holiday",
                "business_calendar_closure",
                "authority_limit",
                "organisation_regulatory_binding",
                "bylaw_policy_version",
                "notification_template",
                "notification_dispatch",
                "stored_object",
                "tenant_blind_index_key",
                "member_identifier",
                "employer",
                "member_employment",
                "data_subject_request",
                "member_document",
                "member_revision",
                "kyc_review",
                "member_transition_reason",
                "maker_checker_switch_request",
                "member_status_request",
                "member_exit",
                "member_exit_dropped_cancellation",
                "member_acknowledgement",
                "member_import_batch",
                "share_account",
                "share_balance",
                "share_capital_total",
                "share_movement",
                "dividend_allocation",
                "dividend_declaration",
                "dividend_product_rate",
                "share_offset",
                "share_opening_line",
                "file_profile",
                "settlement_account",
                "till",
                "till_session",
                "cash_transfer",
                "statement_import",
                "statement_line",
                "member_payout_account",
                "payout_batch",
                "payout_instruction",
                "receipt",
                "receipt_allocation",
                "receipt_reversal",
                "checkoff_cycle",
                "suspense_item",
                "suspense_resolution",
                "teller_approval",
                "reconciliation_exception",
                "cheque",
                "checkoff_remittance",
                "checkoff_remittance_line",
                "business_date_override",
                "deposit_account",
                "deposit_account_request",
                "deposit_balance",
                "deposit_charge_run",
                "deposit_hold",
                "deposit_offset",
                "deposit_opening_line",
                "deposit_product",
                "deposit_product_version",
                "deposit_refund",
                "deposit_term",
                "approval_policy",
                "loan_account",
                "loan_opening_line",
                "loan_accrual_run",
                "loan_application",
                "loan_application_stage",
                "loan_decision",
                "loan_disbursement",
                "loan_document",
                "loan_insider",
                "loan_product",
                "loan_product_version",
                "core_capital_figure",
                "loan_adjustment",
                "guarantee",
                "guarantee_lien",
                "interest_accrual_run",
                "rebate_allocation",
                "rebate_declaration",
                "savings_withdrawal",
                "share_product",
                "share_product_version",
                "share_reversal",
                "share_transfer",
                "standing_instruction",
                "standing_instruction_run",
                "unclaimed_asset_case",
            )

        /** Every table the application may only append to or delete from, never `UPDATE`. */
        val APPEND_ONLY_TABLES =
            NarrowedTablePrivileges.TABLES
                .filterValues { "UPDATE" !in it.tablePrivileges && it.updatableColumns.isEmpty() }
                .keys
                .toList()

        val STARTER_PREFIXES = NarrowedTablePrivileges.STARTER_TABLE_PREFIXES

        /** Where V42 puts the starter-managed tables, off every owner search_path. */
        const val RUNTIME_SCHEMA = "platform_runtime"
    }
}
