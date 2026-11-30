package com.finaxis.platform.foundation

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers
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
    fun `posting_request and the reconciliation run are updatable on their state columns only`() {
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
        val APPEND_ONLY = setOf("SELECT", "INSERT")

        /** Table-level privileges; column-level `UPDATE` grants are in [COLUMN_UPDATES]. */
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
                mapOf(
                    "journal_entry" to APPEND_ONLY,
                    "journal_line" to APPEND_ONLY,
                    "posting_request" to APPEND_ONLY,
                    "control_account_reconciliation_run" to APPEND_ONLY,
                    "gl_account_transition_log" to APPEND_ONLY,
                    "fiscal_period_transition_log" to APPEND_ONLY,
                    "posting_rule_version_transition_log" to APPEND_ONLY,
                    "manual_journal_transition_log" to APPEND_ONLY,
                    "gl_account" to setOf("SELECT", "INSERT", "UPDATE"),
                    "audit_event" to setOf("SELECT", "INSERT", "DELETE"),
                    "flyway_schema_history" to setOf("SELECT"),
                )

        val COLUMN_UPDATES: Map<String, Set<String>> =
            mapOf(
                "posting_request" to
                    setOf(
                        "status",
                        "posted_at",
                        "posting_rule_version_id",
                        "updated_at",
                        "updated_by",
                        "row_version",
                    ),
                "control_account_reconciliation_run" to
                    setOf(
                        "status",
                        "resolution_reason",
                        "resolved_by",
                        "resolved_at",
                        "updated_at",
                        "updated_by",
                        "row_version",
                    ),
                "journal_entry" to emptySet(),
                "journal_line" to emptySet(),
            )

        val STARTER_PREFIXES = listOf("jobrunr_", "outbox_", "event_publication")

        /** Where V42 puts the starter-managed tables, off every owner search_path. */
        const val RUNTIME_SCHEMA = "platform_runtime"
    }
}
