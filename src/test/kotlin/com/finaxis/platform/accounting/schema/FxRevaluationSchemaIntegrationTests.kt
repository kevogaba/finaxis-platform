package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.PERIOD_DAY
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertViolates
import com.finaxis.platform.common.id.uuidV7
import org.flywaydb.core.Flyway
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.test.context.TestConstructor
import java.io.File
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `V54` (#445, ADR 0055) on the context's schema, through the application's own connection, with a
 * violation injected for every rule it adds: the monetary flag and its class, the `FX_REVALUATION`
 * designation's shape and uniqueness (and the closed set it still is), the zero foreign amount on
 * a line and the entry type that carries it, and the run and line evidence tables.
 *
 * The backfill, which `V54` is not re-runnable to prove, is shown on a scratch database migrated to
 * `V53` and then to the latest version, as `AccountCurrencyMigrationIntegrationTests` does for
 * `V48`; the operator review query is run from `docs/operations/sql`. The permissions are
 * `FxRevaluationPermissionMigrationTests`', the application role's grants
 * `ApplicationRolePrivilegesTests`', and the engine's half `FxRevaluationLedgerIntegrationTests`'.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class FxRevaluationSchemaIntegrationTests(
    dsl: DSLContext,
    private val jdbcTemplate: JdbcTemplate,
    private val flyway: Flyway,
) {
    private val journals = JournalSchemaFixture(dsl)
    private val chart = AccountingSchemaFixture(jdbcTemplate)

    // ---- the monetary flag ---------------------------------------------------------------------

    @Test
    fun `the flag is required, and only an asset or a liability may carry it`() {
        val organisationId = chart.createOrganisation("v54-monetary")
        assertViolates("is_monetary") {
            jdbcTemplate.update(
                """
                INSERT INTO gl_account (
                    organisation_id, account_code, account_name, account_class, account_usage,
                    status, currency_code, created_at, updated_at
                )
                VALUES (?, '1010', 'No flag', 'ASSET', 'POSTABLE', 'ACTIVE', 'KES', NOW(), NOW())
                """.trimIndent(),
                organisationId,
            )
        }
        listOf("EQUITY", "INCOME", "EXPENSE").forEachIndexed { index, accountClass ->
            assertViolates("chk_gl_account_monetary_class") {
                chart.insertAccount(
                    organisationId,
                    "30$index",
                    accountClass = accountClass,
                    isMonetary = true,
                )
            }
        }
        chart.insertAccount(
            organisationId,
            "1010",
            "ASSET",
            currencyCode = "USD",
            isMonetary = true,
        )
        chart.insertAccount(organisationId, "2010", "LIABILITY", isMonetary = true)
        chart.insertAccount(organisationId, "3010", "EQUITY", isMonetary = false)
    }

    // ---- the designation -----------------------------------------------------------------------

    @Test
    fun `the revaluation account is a postable, non-manual, non-control income or expense`() {
        val organisationId = chart.createOrganisation("v54-designation-shape")

        listOf(
            Shape("5011", accountClass = "ASSET"),
            Shape("5012", accountClass = "EQUITY"),
            Shape("5013", manual = true),
            Shape("5014", usage = "HEADER"),
            Shape("5015", controlKind = "SUSPENSE"),
        ).forEach { shape ->
            assertViolates("chk_gl_account_designation_fx_revaluation") {
                chart.insertAccount(
                    organisationId,
                    shape.code,
                    accountClass = shape.accountClass,
                    usage = shape.usage,
                    manualPostingAllowed = shape.manual,
                    controlKind = shape.controlKind,
                    designation = FX_REVALUATION,
                )
            }
        }
        assertViolates("chk_gl_account_designation") {
            chart.insertAccount(
                organisationId,
                "5016",
                accountClass = "EQUITY",
                designation = "SOME_FUTURE_DESIGNATION",
            )
        }

        chart.insertAccount(organisationId, "5001", "EXPENSE", designation = FX_REVALUATION)
        chart.insertAccount(
            organisationId,
            "5002",
            "EXPENSE",
            manualPostingAllowed = true,
            designation = FX_ROUNDING,
        )
    }

    @Test
    fun `a tenant has one live revaluation account, and a cancelled one is not counted`() {
        val organisationId = chart.createOrganisation("v54-designation-unique")
        chart.insertAccount(organisationId, "5001", "EXPENSE", designation = FX_REVALUATION)

        assertViolates("uq_gl_account_designation") {
            chart.insertAccount(organisationId, "5002", "INCOME", designation = FX_REVALUATION)
        }
        // Another tenant has its own, and so does the same tenant for the other designation.
        chart.insertAccount(
            chart.createOrganisation("v54-designation-other"),
            "5001",
            "EXPENSE",
            designation = FX_REVALUATION,
        )
        chart.insertAccount(
            organisationId,
            "5003",
            "EXPENSE",
            manualPostingAllowed = true,
            designation = FX_ROUNDING,
        )
        chart.insertAccount(
            organisationId,
            "5004",
            "EXPENSE",
            status = "CANCELLED",
            designation = FX_REVALUATION,
        )
    }

    // ---- a zero foreign amount -----------------------------------------------------------------

    @Test
    fun `a zero own-currency amount needs a foreign currency and a functional amount`() {
        val tenant = journals.createTenant("v54-zero-line")
        val usd = journals.insertAccount(tenant.organisationId, "1020", "ASSET", "USD", true)
        journals.inRolledBackTransaction { journal ->
            val entry = journal.insertJournalEntry(tenant, entryType = "REVALUATION")
            journal.insertJournalLine(
                tenant,
                entry,
                glAccountId = usd,
                currencyCode = "USD",
                amount = BigDecimal.ZERO,
                functionalAmount = BigDecimal("200.000000"),
                exchangeRate = BigDecimal("132"),
            )

            // The functional amount is never zero, whatever the currency.
            assertViolates("chk_journal_line_functional_amount") {
                journal.inTransaction {
                    it.insertJournalLine(
                        tenant,
                        entry,
                        lineNumber = 2,
                        glAccountId = usd,
                        currencyCode = "USD",
                        amount = BigDecimal.ZERO,
                        functionalAmount = BigDecimal.ZERO,
                        exchangeRate = BigDecimal("132"),
                    )
                }
            }
            // A functional-currency line has no rate to move, so a zero amount is an empty line.
            assertViolates("chk_journal_line_amount") {
                journal.inTransaction {
                    it.insertJournalLine(
                        tenant,
                        entry,
                        lineNumber = 2,
                        amount = BigDecimal.ZERO,
                        functionalAmount = BigDecimal.ZERO,
                    )
                }
            }
            assertViolates("chk_journal_line_amount") {
                journal.inTransaction {
                    it.insertJournalLine(
                        tenant,
                        entry,
                        lineNumber = 2,
                        currencyCode = "USD",
                        glAccountId = usd,
                        amount = BigDecimal("-1.000000"),
                        functionalAmount = BigDecimal("132.000000"),
                        exchangeRate = BigDecimal("132"),
                    )
                }
            }
        }
    }

    @Test
    fun `REVALUATION is a journal entry type and a made-up one is still refused`() {
        val tenant = journals.createTenant("v54-entry-type")
        journals.inRolledBackTransaction { journal ->
            journal.insertJournalEntry(tenant, entryType = "REVALUATION")
            assertViolates("chk_journal_entry_type") {
                journal.inTransaction { it.insertJournalEntry(tenant, entryType = "REVALUING") }
            }
        }
    }

    // ---- the evidence tables -------------------------------------------------------------------

    @Test
    fun `a run's counts and numbering are checked`() {
        val tenant = journals.createTenant("v54-run")
        insertRun(tenant, runNumber = 1, considered = 3, adjusted = 2, posted = 1)
        insertRun(tenant, runNumber = 2, considered = 0, adjusted = 0, posted = 0)

        assertViolates("uq_fx_revaluation_run_number") {
            insertRun(tenant, runNumber = 1, considered = 0, adjusted = 0, posted = 0)
        }
        assertViolates("chk_fx_revaluation_run_number") {
            insertRun(tenant, runNumber = 0, considered = 0, adjusted = 0, posted = 0)
        }
        assertViolates("chk_fx_revaluation_run_counts") {
            insertRun(tenant, runNumber = 3, considered = 1, adjusted = 2, posted = 1)
        }
        assertViolates("chk_fx_revaluation_run_counts") {
            insertRun(tenant, runNumber = 3, considered = 3, adjusted = 1, posted = 2)
        }
        assertViolates("chk_fx_revaluation_run_journals") {
            insertRun(tenant, runNumber = 3, considered = 3, adjusted = 1, posted = 0)
        }
    }

    @Test
    fun `a line's arithmetic, journal link, rate, currency and position are checked`() {
        val tenant = journals.createTenant("v54-line")
        val usd = journals.insertAccount(tenant.organisationId, "1020", "ASSET", "USD", true)
        val rate = insertClosingRate(tenant, "USD")
        val journal = journals.insertBalancedJournal(tenant)
        val run = insertRun(tenant, runNumber = 1, considered = 3, adjusted = 2, posted = 1)

        val secondRun = insertRun(tenant, runNumber = 2, considered = 0, adjusted = 0, posted = 0)

        fun line(
            balance: String,
            target: String,
            adjustment: String,
            journal: UUID? = null,
            branch: Boolean = true,
            currency: String = "USD",
            closingRate: String = "132",
            runId: UUID = run,
        ) = insertLine(
            tenant,
            LineKeys(runId, usd, rate, branch, currency),
            LineAmounts(balance, target, adjustment, closingRate),
            journal,
        )

        // 100 USD carried at 13000 KES, a closing rate of 132: target 13200, adjustment 200.
        line("13000", "13200", "200", journal)
        // An account already at the rate needs nothing, and so has no journal.
        line("13200", "13200", "0", branch = false)

        assertViolates("chk_fx_revaluation_line_adjustment") {
            line("13000", "13200", "199", journal)
        }
        assertViolates("chk_fx_revaluation_line_journal_link") { line("13000", "13200", "200") }
        assertViolates("chk_fx_revaluation_line_journal_link") {
            line("13200", "13200", "0", journal)
        }
        assertViolates("chk_fx_revaluation_line_rate") { line("1", "1", "0", closingRate = "0") }
        assertViolates("uq_fx_revaluation_line_position") { line("1", "1", "0") }
        assertViolates("uq_fx_revaluation_line_position") { line("1", "1", "0", branch = false) }
        assertViolates("fk_fx_revaluation_line_account_currency") {
            line("1", "1", "0", currency = "EUR", runId = secondRun)
        }
    }

    // ---- the backfill and the operator review --------------------------------------------------

    @Test
    fun `the migration flags assets and liabilities and writes nothing else of the account`() {
        withDatabaseAt("53") { scratch, migrate ->
            val organisationId = scratchOrganisation(scratch)
            val accounts =
                listOf("ASSET", "LIABILITY", "EQUITY", "INCOME", "EXPENSE").associateWith {
                    scratchAccount(scratch, organisationId, "9$it".take(8), it)
                }
            val untouched = scratch.queryForMap(AUDIT_COLUMNS, accounts.getValue("ASSET"))

            migrate()

            val flags =
                accounts.mapValues { (_, id) ->
                    scratch.queryForObject(
                        "SELECT is_monetary FROM gl_account WHERE id = ?",
                        Boolean::class.java,
                        id,
                    )
                }
            assertEquals(
                mapOf(
                    "ASSET" to true,
                    "LIABILITY" to true,
                    "EQUITY" to false,
                    "INCOME" to false,
                    "EXPENSE" to false,
                ),
                flags,
            )
            assertEquals(untouched, scratch.queryForMap(AUDIT_COLUMNS, accounts.getValue("ASSET")))
            assertEquals(
                "NO",
                scratch.queryForObject(
                    "SELECT is_nullable FROM information_schema.columns " +
                        "WHERE table_name = 'gl_account' AND column_name = 'is_monetary'",
                    String::class.java,
                ),
            )
        }
    }

    @Test
    fun `the review lists the foreign accounts a run would revalue and the ones it would not`() {
        val organisationId = chart.createOrganisation("v54-review")
        chart.insertAccount(
            organisationId,
            "1010",
            "ASSET",
            currencyCode = "USD",
            isMonetary = true,
        )
        chart.insertAccount(
            organisationId,
            "1500",
            "ASSET",
            currencyCode = "EUR",
            isMonetary = false,
        )
        chart.insertAccount(
            organisationId,
            "2010",
            "LIABILITY",
            currencyCode = "USD",
            isMonetary = true,
        )
        chart.insertAccount(organisationId, "1020", "ASSET")
        chart.insertAccount(organisationId, "3010", "EQUITY")
        chart.insertAccount(
            organisationId,
            "1900",
            "ASSET",
            currencyCode = "GBP",
            status = "CANCELLED",
        )

        val rows =
            jdbcTemplate.queryForList(
                reviewQuery().replace(":organisation_id", "'$organisationId'::uuid"),
            )

        assertEquals(listOf("1010", "1500", "2010"), rows.map { it["code"] })
        assertEquals(listOf(true, false, true), rows.map { it["is_monetary"] })
        assertTrue(rows.all { (it["review_reason"] as String).isNotBlank() })
    }

    // ---- helpers -------------------------------------------------------------------------------

    private data class Shape(
        val code: String,
        val accountClass: String = "EXPENSE",
        val usage: String = "POSTABLE",
        val manual: Boolean = false,
        val controlKind: String? = null,
    )

    private fun insertRun(
        tenant: JournalSchemaFixture.Tenant,
        runNumber: Int,
        considered: Int,
        adjusted: Int,
        posted: Int,
    ): UUID =
        jdbcTemplate.queryForObject(
            """
            INSERT INTO fx_revaluation_run (
                organisation_id, fiscal_period_id, run_number, revaluation_date,
                functional_currency_code, lines_considered, lines_adjusted, journals_posted,
                created_at, created_by
            )
            VALUES (?, ?, ?, ?, 'KES', ?, ?, ?, NOW(), ?)
            RETURNING id
            """.trimIndent(),
            UUID::class.java,
            tenant.organisationId,
            tenant.fiscalPeriodId,
            runNumber,
            PERIOD_DAY,
            considered,
            adjusted,
            posted,
            uuidV7(),
        )!!

    private fun insertClosingRate(
        tenant: JournalSchemaFixture.Tenant,
        currency: String,
    ): UUID {
        val proposer = uuidV7()
        return jdbcTemplate.queryForObject(
            """
            INSERT INTO exchange_rate (
                organisation_id, currency_code, functional_currency_code, rate_type, rate_date,
                functional_per_unit_rate, status, proposed_by, proposed_at, decided_by,
                decided_at, created_at, updated_at
            )
            VALUES (?, ?, 'KES', 'CLOSING', ?, 132, 'APPROVED', ?, NOW(), ?, NOW(), NOW(), NOW())
            RETURNING id
            """.trimIndent(),
            UUID::class.java,
            tenant.organisationId,
            currency,
            PERIOD_DAY,
            proposer,
            uuidV7(),
        )!!
    }

    private data class LineKeys(
        val run: UUID,
        val account: UUID,
        val rate: UUID,
        val branch: Boolean,
        val currency: String,
    )

    private data class LineAmounts(
        val balance: String,
        val target: String,
        val adjustment: String,
        val closingRate: String,
    )

    private fun insertLine(
        tenant: JournalSchemaFixture.Tenant,
        keys: LineKeys,
        amounts: LineAmounts,
        journal: UUID?,
    ) {
        jdbcTemplate.update(
            """
            INSERT INTO fx_revaluation_line (
                organisation_id, run_id, gl_account_id, branch_id, currency_code, foreign_balance,
                functional_balance, closing_rate, exchange_rate_id, target_functional,
                adjustment_functional, journal_entry_id, created_at, created_by
            )
            VALUES (?, ?, ?, ?, ?, 100, ?, ?, ?, ?, ?, ?, NOW(), ?)
            """.trimIndent(),
            tenant.organisationId,
            keys.run,
            keys.account,
            if (keys.branch) tenant.branchId else null,
            keys.currency,
            BigDecimal(amounts.balance),
            BigDecimal(amounts.closingRate),
            keys.rate,
            BigDecimal(amounts.target),
            BigDecimal(amounts.adjustment),
            journal,
            uuidV7(),
        )
    }

    private fun reviewQuery(): String =
        File("docs/operations/sql/fx-revaluation-monetary-flag-review.sql")
            .readText()
            .lineSequence()
            .filterNot { it.trimStart().startsWith("--") }
            .joinToString("\n")
            .trimEnd()
            .removeSuffix(";")

    private fun withDatabaseAt(
        version: String,
        block: (JdbcTemplate, () -> Unit) -> Unit,
    ) {
        val name = "v54_${uuidV7().toString().replace("-", "")}"
        SharedTestContainers.executeAsSuperuser("CREATE DATABASE $name")
        val (user, password) = SharedTestContainers.superuser
        val source = DriverManagerDataSource(SharedTestContainers.jdbcUrl(name), user, password)
        try {
            val configured =
                Flyway
                    .configure()
                    .configuration(flyway.configuration)
                    .configuration(mapOf("flyway.postgresql.transactional.lock" to "false"))
                    .dataSource(source)
            configured.target(version).load().migrate()
            block(JdbcTemplate(source)) { configured.target("latest").load().migrate() }
        } finally {
            SharedTestContainers.executeAsSuperuser("DROP DATABASE $name WITH (FORCE)")
        }
    }

    private fun scratchOrganisation(scratch: JdbcTemplate): UUID =
        scratch.queryForObject(
            """
            INSERT INTO organisation (
                tenant_code, display_name, country_code, base_currency_code, timezone, status,
                created_at, updated_at
            )
            VALUES (?, 'V54 tenant', 'KE', 'KES', 'Africa/Nairobi', 'ACTIVE', NOW(), NOW())
            RETURNING id
            """.trimIndent(),
            UUID::class.java,
            "v54-${uuidV7()}",
        )!!

    /** A `V53` account: it has a currency (`V48`) and no monetary flag yet. */
    private fun scratchAccount(
        scratch: JdbcTemplate,
        organisationId: UUID,
        code: String,
        accountClass: String,
    ): UUID =
        scratch.queryForObject(
            """
            INSERT INTO gl_account (
                organisation_id, account_code, account_name, account_class, account_usage,
                manual_posting_allowed, status, currency_code, created_at, updated_at
            )
            VALUES (?, ?, ?, ?, 'POSTABLE', TRUE, 'ACTIVE', 'USD', ?, ?)
            RETURNING id
            """.trimIndent(),
            UUID::class.java,
            organisationId,
            code,
            "Account $code",
            accountClass,
            OffsetDateTime.parse("2026-01-01T00:00:00Z"),
            OffsetDateTime.parse("2026-01-01T00:00:00Z"),
        )!!

    private companion object {
        const val FX_REVALUATION = "FX_REVALUATION"
        const val FX_ROUNDING = "FX_ROUNDING"
        const val AUDIT_COLUMNS =
            "SELECT updated_at, updated_by, row_version FROM gl_account WHERE id = ?"
    }
}
