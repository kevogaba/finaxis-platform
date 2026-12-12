package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.PERIOD_DAY
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.VALID_FINGERPRINT
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertViolates
import com.finaxis.platform.common.id.uuidV7
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.FlywayException
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `V48`'s backfills, its fail-closed pre-condition, the currency column's own shape and the
 * manual-journal conversion pair (#122, ADR 0050); the keys and the designation are
 * `AccountCurrencySchemaIntegrationTests`'.
 *
 * The backfills and the pre-condition are proved on a scratch database migrated to `V47`, seeded
 * with the rows an upgraded installation holds, and then migrated to the latest version with the
 * application's own Flyway configuration, as the owner (the `AuditIndexMigrationTests`
 * precedent): `V48` is not re-runnable, so the file cannot be run a second time on the shared
 * schema. The constraints are proved on the context's schema through the application's own
 * connection.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class AccountCurrencyMigrationIntegrationTests(
    private val jdbcTemplate: JdbcTemplate,
    private val flyway: Flyway,
) {
    private val chart = AccountingSchemaFixture(jdbcTemplate)

    // ---- the account's currency ----------------------------------------------------------------

    @Test
    fun `every account takes its organisation's base currency, and a currency is required`() {
        withDatabaseAt("47") { scratch, migrate ->
            val kes = scratchOrganisation(scratch, "KES")
            val ugx = scratchOrganisation(scratch, "UGX")
            val kesAccount = scratchAccount(scratch, kes, "1010")
            val ugxAccount = scratchAccount(scratch, ugx, "1010")

            migrate()

            assertEquals("KES", currencyOf(scratch, kesAccount))
            assertEquals("UGX", currencyOf(scratch, ugxAccount))
            assertEquals(
                0,
                scratch.queryForObject(
                    "SELECT count(*) FROM gl_account WHERE currency_code IS NULL",
                    Int::class.java,
                ),
            )
            assertEquals(
                "NO",
                scratch.queryForObject(
                    "SELECT is_nullable FROM information_schema.columns " +
                        "WHERE table_name = 'gl_account' AND column_name = 'currency_code'",
                    String::class.java,
                ),
            )
            assertNull(
                scratch.queryForObject(
                    "SELECT column_default FROM information_schema.columns " +
                        "WHERE table_name = 'gl_account' AND column_name = 'currency_code'",
                    String::class.java,
                ),
                "no default: a default cannot read the organisation",
            )
        }
        assertViolates("currency_code") {
            jdbcTemplate.update(
                """
                INSERT INTO gl_account (
                    organisation_id, account_code, account_name, account_class, account_usage,
                    status, created_at, updated_at
                )
                VALUES (?, '1010', 'No currency', 'ASSET', 'POSTABLE', 'ACTIVE', NOW(), NOW())
                """.trimIndent(),
                chart.createOrganisation("v48-no-currency"),
            )
        }
        assertViolates("chk_gl_account_currency") {
            chart.insertAccount(
                chart.createOrganisation("v48-lower-currency"),
                "1010",
                currencyCode = "usd",
            )
        }
    }

    // ---- the manual-journal conversion pair ----------------------------------------------------

    @Test
    fun `the manual-journal conversion pair is both or neither, each half positive`() {
        val organisationId = chart.createOrganisation("v48-manual-pair")
        val account = chart.insertAccount(organisationId, "1010", manualPostingAllowed = true)
        val draft = manualJournal(jdbcTemplate, organisationId)

        assertViolates("chk_manual_journal_line_conversion_pair") {
            manualLine(jdbcTemplate, organisationId, draft, account, 1, rate = "130")
        }
        assertViolates("chk_manual_journal_line_conversion_pair") {
            manualLine(jdbcTemplate, organisationId, draft, account, 1, functional = "1300")
        }
        assertViolates("chk_manual_journal_line_exchange_rate") {
            manualLine(jdbcTemplate, organisationId, draft, account, 1, "0", "1300")
        }
        assertViolates("chk_manual_journal_line_functional_amount") {
            manualLine(jdbcTemplate, organisationId, draft, account, 1, "130", "0")
        }

        manualLine(jdbcTemplate, organisationId, draft, account, 1)
        manualLine(jdbcTemplate, organisationId, draft, account, 2, "130", "1300", "USD")
    }

    @Test
    fun `the backfill fills exactly the lines in their tenant's functional currency`() {
        withDatabaseAt("47") { scratch, migrate ->
            val kes = scratchOrganisation(scratch, "KES")
            val ugx = scratchOrganisation(scratch, "UGX")
            val kesAccount = scratchAccount(scratch, kes, "1010")
            val ugxAccount = scratchAccount(scratch, ugx, "1010")
            val kesDraft = manualJournal(scratch, kes)
            val ugxDraft = manualJournal(scratch, ugx)
            val functional = manualLine(scratch, kes, kesDraft, kesAccount, 1, currency = "KES")
            val foreign = manualLine(scratch, kes, kesDraft, kesAccount, 2, currency = "USD")
            val otherTenant = manualLine(scratch, ugx, ugxDraft, ugxAccount, 1, currency = "UGX")
            val untouched =
                scratch.queryForMap(
                    "SELECT updated_at, row_version FROM manual_journal_line WHERE id = ?",
                    functional,
                )

            migrate()

            assertEquals(BigDecimal.ONE to BigDecimal("100"), conversionOf(scratch, functional))
            assertEquals(null to null, conversionOf(scratch, foreign))
            assertEquals(BigDecimal.ONE to BigDecimal("100"), conversionOf(scratch, otherTenant))
            assertEquals(
                untouched,
                scratch.queryForMap(
                    "SELECT updated_at, row_version FROM manual_journal_line WHERE id = ?",
                    functional,
                ),
                "the backfill writes only the two new columns",
            )
        }
    }

    // ---- the pre-condition ---------------------------------------------------------------------

    @Test
    fun `the migration refuses, naming the first line, a line outside its account's currency`() {
        withDatabaseAt("47") { scratch, migrate ->
            val organisationId = scratchOrganisation(scratch, "KES")
            val ledger = scratchLedger(scratch, organisationId)
            // A USD journal in a KES tenant, which V40's key admitted as long as the header was in
            // USD too. Every account is backfilled with KES, so V48's key cannot hold over it.
            scratchForeignJournal(scratch, organisationId, ledger)
            val first =
                scratch.queryForObject(
                    "SELECT id FROM journal_line ORDER BY id LIMIT 1",
                    UUID::class.java,
                )

            val failure = assertFailsWith<FlywayException> { migrate() }

            val message =
                generateSequence<Throwable>(failure) { it.cause }.joinToString(" | ") {
                    it.message.orEmpty()
                }
            assertTrue("V48 refused: 2 journal_line row(s)" in message, message)
            assertTrue("first journal_line: $first" in message, message)
            assertEquals(
                0,
                scratch.queryForObject(
                    "SELECT count(*) FROM information_schema.columns " +
                        "WHERE table_name = 'gl_account' AND column_name = 'currency_code'",
                    Int::class.java,
                ),
                "one transaction: nothing of V48 is left behind",
            )
        }
    }

    // ---- helpers -------------------------------------------------------------------------------

    /**
     * Runs [block] against a scratch database migrated to [version] with the application's own
     * Flyway configuration, handing it the database and a function that migrates it to the latest
     * version. As the server's superuser, the owner Flyway migrates as.
     */
    private fun withDatabaseAt(
        version: String,
        block: (JdbcTemplate, () -> Unit) -> Unit,
    ) {
        val name = "v48_${uuidV7().toString().replace("-", "")}"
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

    private fun scratchOrganisation(
        scratch: JdbcTemplate,
        currency: String,
    ): UUID =
        scratch.queryForObject(
            """
            INSERT INTO organisation (
                tenant_code, display_name, country_code, base_currency_code, timezone, status,
                created_at, updated_at
            )
            VALUES (?, 'V48 tenant', 'KE', ?, 'Africa/Nairobi', 'ACTIVE', NOW(), NOW())
            RETURNING id
            """.trimIndent(),
            UUID::class.java,
            "v48-${uuidV7()}",
            currency,
        )!!

    /** A `V47` account: no currency column exists yet. */
    private fun scratchAccount(
        scratch: JdbcTemplate,
        organisationId: UUID,
        code: String,
        accountClass: String = "ASSET",
    ): UUID =
        scratch.queryForObject(
            """
            INSERT INTO gl_account (
                organisation_id, account_code, account_name, account_class, account_usage,
                manual_posting_allowed, status, created_at, updated_at
            )
            VALUES (?, ?, ?, ?, 'POSTABLE', TRUE, 'ACTIVE', NOW(), NOW())
            RETURNING id
            """.trimIndent(),
            UUID::class.java,
            organisationId,
            code,
            "Account $code",
            accountClass,
        )!!

    private fun currencyOf(
        scratch: JdbcTemplate,
        accountId: UUID,
    ): String? =
        scratch.queryForObject(
            "SELECT currency_code FROM gl_account WHERE id = ?",
            String::class.java,
            accountId,
        )

    private data class ScratchLedger(
        val periodId: UUID,
        val debitAccountId: UUID,
        val creditAccountId: UUID,
    )

    private fun scratchLedger(
        scratch: JdbcTemplate,
        organisationId: UUID,
    ): ScratchLedger {
        val yearId =
            scratch.queryForObject(
                """
                INSERT INTO accounting_fiscal_year (
                    organisation_id, year_code, year_name, start_date, end_date, created_at,
                    updated_at
                )
                VALUES (?, 'FY2026', 'Year 2026', DATE '2026-01-01', DATE '2026-12-31', NOW(),
                        NOW())
                RETURNING id
                """.trimIndent(),
                UUID::class.java,
                organisationId,
            )!!
        val periodId =
            scratch.queryForObject(
                """
                INSERT INTO accounting_fiscal_period (
                    organisation_id, fiscal_year_id, period_number, period_name, start_date,
                    end_date, status, created_at, updated_at
                )
                VALUES (?, ?, 8, 'Period 8', DATE '2026-08-01', DATE '2026-08-31', 'OPEN', NOW(),
                        NOW())
                RETURNING id
                """.trimIndent(),
                UUID::class.java,
                organisationId,
                yearId,
            )!!
        return ScratchLedger(
            periodId = periodId,
            debitAccountId = scratchAccount(scratch, organisationId, "1010"),
            creditAccountId = scratchAccount(scratch, organisationId, "2010", "LIABILITY"),
        )
    }

    /**
     * Commits one balanced USD journal of two lines (10 USD at 130 each side) and returns the
     * lines' ids: header and lines in one transaction, as `V46` requires.
     */
    private fun scratchForeignJournal(
        scratch: JdbcTemplate,
        organisationId: UUID,
        ledger: ScratchLedger,
    ): List<UUID> =
        requireNotNull(
            TransactionTemplate(DataSourceTransactionManager(requireNotNull(scratch.dataSource)))
                .execute { insertForeignJournal(scratch, organisationId, ledger) },
        )

    private fun insertForeignJournal(
        scratch: JdbcTemplate,
        organisationId: UUID,
        ledger: ScratchLedger,
    ): List<UUID> {
        val requestId = insertForeignRequest(scratch, organisationId)
        val entryId = insertForeignEntry(scratch, organisationId, ledger.periodId, requestId)
        return listOf(
            1 to ("DEBIT" to ledger.debitAccountId),
            2 to ("CREDIT" to ledger.creditAccountId),
        ).map { (number, line) ->
            scratch.queryForObject(
                """
                INSERT INTO journal_line (
                    organisation_id, journal_entry_id, line_number, gl_account_id,
                    fiscal_period_id, posting_date, direction, currency_code, amount,
                    functional_currency_code, functional_amount, exchange_rate, source_module,
                    created_at
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, 'USD', 10, 'KES', 1300, 130, 'savings', NOW())
                RETURNING id
                """.trimIndent(),
                UUID::class.java,
                organisationId,
                entryId,
                number,
                line.second,
                ledger.periodId,
                PERIOD_DAY,
                line.first,
            )!!
        }
    }

    private fun insertForeignRequest(
        scratch: JdbcTemplate,
        organisationId: UUID,
    ): UUID =
        scratch.queryForObject(
            """
            INSERT INTO posting_request (
                organisation_id, source_module, source_entity_type, source_entity_id,
                source_reference, event_code, request_fingerprint, business_date,
                transaction_date, value_date, posting_date, currency_code, status, posted_at,
                created_at, updated_at
            )
            VALUES (?, 'savings', 'SAVINGS_DEPOSIT', ?, 'v48-foreign', 'SAVINGS_DEPOSIT', ?,
                    ?, ?, ?, ?, 'USD', 'POSTED', NOW(), NOW(), NOW())
            RETURNING id
            """.trimIndent(),
            UUID::class.java,
            organisationId,
            uuidV7(),
            VALID_FINGERPRINT,
            PERIOD_DAY,
            PERIOD_DAY,
            PERIOD_DAY,
            PERIOD_DAY,
        )!!

    private fun insertForeignEntry(
        scratch: JdbcTemplate,
        organisationId: UUID,
        periodId: UUID,
        requestId: UUID,
    ): UUID =
        scratch.queryForObject(
            """
            INSERT INTO journal_entry (
                organisation_id, posting_request_id, fiscal_period_id, entry_number,
                entry_type, business_date, transaction_date, value_date, posting_date,
                currency_code, functional_currency_code, total_debit_functional,
                total_credit_functional, line_count, posted_at, created_at
            )
            VALUES (?, ?, ?, 1, 'STANDARD', ?, ?, ?, ?, 'USD', 'KES', 1300, 1300, 2, NOW(),
                    NOW())
            RETURNING id
            """.trimIndent(),
            UUID::class.java,
            organisationId,
            requestId,
            periodId,
            PERIOD_DAY,
            PERIOD_DAY,
            PERIOD_DAY,
            PERIOD_DAY,
        )!!

    private fun manualJournal(
        template: JdbcTemplate,
        organisationId: UUID,
    ): UUID =
        template.queryForObject(
            """
            INSERT INTO manual_journal (
                organisation_id, title, narrative, status, created_at, updated_at
            )
            VALUES (?, 'V48 draft', 'A draft for the conversion pair', 'DRAFT', NOW(), NOW())
            RETURNING id
            """.trimIndent(),
            UUID::class.java,
            organisationId,
        )!!

    /** One 100.00 debit line; [rate] and [functional] are inserted only when given. */
    @Suppress("LongParameterList")
    private fun manualLine(
        template: JdbcTemplate,
        organisationId: UUID,
        journalId: UUID,
        accountId: UUID,
        number: Int,
        rate: String? = null,
        functional: String? = null,
        currency: String = "KES",
    ): UUID {
        val conversion =
            listOfNotNull(rate?.let { "exchange_rate" }, functional?.let { "functional_amount" })
        val columns = (BASE_LINE_COLUMNS + conversion).joinToString(", ")
        val values = listOfNotNull(rate?.toBigDecimal(), functional?.toBigDecimal())
        return template.queryForObject(
            "INSERT INTO manual_journal_line ($columns) VALUES (" +
                (BASE_LINE_COLUMNS.indices.map { "?" } + values.map { "?" }).joinToString(", ") +
                ") RETURNING id",
            UUID::class.java,
            organisationId,
            journalId,
            number,
            accountId,
            "DEBIT",
            BigDecimal("100"),
            currency,
            OffsetDateTime.now(),
            OffsetDateTime.now(),
            *values.toTypedArray(),
        )!!
    }

    private fun conversionOf(
        scratch: JdbcTemplate,
        lineId: UUID,
    ): Pair<BigDecimal?, BigDecimal?> =
        scratch
            .queryForMap(
                "SELECT exchange_rate, functional_amount FROM manual_journal_line WHERE id = ?",
                lineId,
            ).let { row ->
                (row["exchange_rate"] as BigDecimal?)?.stripTrailingZeros()?.let(::plain) to
                    (row["functional_amount"] as BigDecimal?)?.stripTrailingZeros()?.let(::plain)
            }

    /** `1E+2` as `100`, so a comparison reads as the number it is. */
    private fun plain(value: BigDecimal): BigDecimal = BigDecimal(value.toPlainString())

    private companion object {
        val BASE_LINE_COLUMNS =
            listOf(
                "organisation_id",
                "manual_journal_id",
                "line_number",
                "gl_account_id",
                "direction",
                "amount",
                "currency_code",
                "created_at",
                "updated_at",
            )
    }
}
