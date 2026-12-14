package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.VALID_FINGERPRINT
import com.finaxis.platform.common.id.uuidV7
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.FlywayException
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * `V51`'s backfill and its fail-closed pre-conditions (#443, ADR 0053 decision 7), proved on a
 * scratch database migrated to `V50` and seeded with the rows an upgraded installation holds: a
 * KES tenant with a functional liability and asset account and a USD asset account, three days of
 * journals that move the USD account at three different rates, and the projection rows a build
 * would have written for them. Each test takes a copy of that database (a template), changes what
 * it needs and migrates it to the latest version with the application's own Flyway configuration,
 * as the owner. `V51` is not re-runnable, so the file cannot be run a second time on the shared
 * schema; the constraints it leaves are [GlAccountDailyBalanceSchemaIntegrationTests]'.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DailyBalanceAccountCurrencyMigrationIntegrationTests(
    private val flyway: Flyway,
) {
    private val template = "v51_tpl_${uuidV7().toString().replace("-", "")}"
    private lateinit var seeded: Seeded

    @BeforeAll
    fun buildTemplate() {
        SharedTestContainers.executeAsSuperuser("CREATE DATABASE $template")
        val scratch = JdbcTemplate(dataSource(template))
        configured(dataSource(template)).target("50").load().migrate()
        seeded = seed(scratch)
    }

    @AfterAll
    fun dropTemplate() {
        SharedTestContainers.executeAsSuperuser("DROP DATABASE $template WITH (FORCE)")
    }

    @Test
    fun `a functional account copies its figures and a foreign account takes the journal's`() {
        withScratch { scratch, migrate ->
            migrate()

            val usd = rows(scratch, seeded.usdAccount)
            assertEquals(listOf("USD", "USD", "USD"), usd.map { it.accountCurrency })
            // 100 USD at 129.5, 100 USD at 130 and a 60 USD credit at 129: the functional figures
            // are the journal's own conversions and the own-currency ones never saw a rate.
            assertEquals(
                listOf("0", "100", "200"),
                usd.map { it.openingAccountCurrency.stripTrailingZeros().toPlainString() },
            )
            assertEquals(
                listOf("100", "100", "0"),
                usd.map { it.debitAccountCurrency.stripTrailingZeros().toPlainString() },
            )
            assertEquals(
                listOf("0", "0", "60"),
                usd.map { it.creditAccountCurrency.stripTrailingZeros().toPlainString() },
            )
            assertEquals(
                0,
                BigDecimal("140").compareTo(usd.last().closingAccountCurrency),
                "200 USD opening less the 60 USD credit",
            )

            val liability = rows(scratch, seeded.liabilityAccount)
            assertEquals(listOf("KES", "KES"), liability.map { it.accountCurrency })
            assertEquals(
                liability.map { it.openingFunctional },
                liability.map { it.openingAccountCurrency },
                "a functional account's own-currency figures are its functional figures",
            )
            assertEquals(
                liability.map { it.creditFunctional },
                liability.map { it.creditAccountCurrency },
            )
        }
    }

    @Test
    fun `branch and head-office foreign series backfill apart across a gap and a reversal`() {
        withScratch { scratch, migrate ->
            val branch = branch(scratch)
            val org = seeded.organisationId
            val usd = seeded.usdAccount
            val liability = seeded.liabilityAccount
            val d20 = LocalDate.of(2026, 8, 20)
            val d22 = LocalDate.of(2026, 8, 22)
            val d25 = LocalDate.of(2026, 8, 25)
            // Branch series: Dr 50 USD at 130, its reversal (Cr 50 USD), then Dr 5 USD at 131
            // after a day nobody touched and one gap. The head-office series moves on the 20th
            // and the 25th, with nothing between: its rows are not adjacent in calendar days.
            journal(scratch, org, seeded.periodId, 10, d20, branch) {
                line(1, DEBIT, usd, "USD", "50", "6500", "130")
                line(2, CREDIT, liability, "KES", "6500", "6500", "1")
            }
            journal(scratch, org, seeded.periodId, 11, d20) {
                line(1, DEBIT, usd, "USD", "10", "1300", "130")
                line(2, CREDIT, liability, "KES", "1300", "1300", "1")
            }
            journal(scratch, org, seeded.periodId, 12, d22, branch) {
                line(1, DEBIT, liability, "KES", "6500", "6500", "1")
                line(2, CREDIT, usd, "USD", "50", "6500", "130")
            }
            journal(scratch, org, seeded.periodId, 13, d25, branch) {
                line(1, DEBIT, usd, "USD", "5", "655", "131")
                line(2, CREDIT, liability, "KES", "655", "655", "1")
            }
            journal(scratch, org, seeded.periodId, 14, d25) {
                line(1, DEBIT, usd, "USD", "7", "917", "131")
                line(2, CREDIT, liability, "KES", "917", "917", "1")
            }
            balance(scratch, org, usd, d20, "0", "6500", "0", 1, branch)
            balance(scratch, org, usd, d22, "6500", "0", "6500", 1, branch)
            balance(scratch, org, usd, d25, "0", "655", "0", 1, branch)
            balance(scratch, org, usd, d20, "18210", "1300", "0", 1)
            balance(scratch, org, usd, d25, "19510", "917", "0", 1)

            migrate()

            // (branch?, date, opening, debit, credit) in USD, per series, in date order.
            assertEquals(
                listOf(
                    listOf("B", "2026-08-20", "0", "50", "0"),
                    listOf("B", "2026-08-22", "50", "0", "50"),
                    listOf("B", "2026-08-25", "0", "5", "0"),
                    listOf("-", "2026-08-10", "0", "100", "0"),
                    listOf("-", "2026-08-11", "100", "100", "0"),
                    listOf("-", "2026-08-12", "200", "0", "60"),
                    listOf("-", "2026-08-20", "140", "10", "0"),
                    listOf("-", "2026-08-25", "150", "7", "0"),
                ),
                ownCurrencySeries(scratch, usd, branch),
            )
        }
    }

    @Test
    fun `the migration leaves the columns not null, generated, and the old key gone`() {
        withScratch { scratch, migrate ->
            migrate()

            assertEquals(
                6,
                scratch.queryForObject(
                    """
                    SELECT count(*) FROM information_schema.columns
                    WHERE table_name = 'gl_account_daily_balance' AND is_nullable = 'NO'
                      AND column_name IN ('account_currency_code', 'opening_signed_account_currency',
                          'debit_account_currency', 'credit_account_currency',
                          'movement_signed_account_currency', 'closing_signed_account_currency')
                    """.trimIndent(),
                    Int::class.java,
                ),
            )
            assertEquals(
                listOf(
                    "movement_signed_account_currency",
                    "closing_signed_account_currency",
                ).sorted(),
                scratch
                    .query(
                        """
                        SELECT column_name FROM information_schema.columns
                        WHERE table_name = 'gl_account_daily_balance'
                          AND is_generated = 'ALWAYS' AND column_name LIKE '%account_currency'
                        """.trimIndent(),
                    ) { rs, _ -> rs.getString(1) }
                    .sorted(),
            )
            assertEquals(
                0,
                scratch.queryForObject(
                    "SELECT count(*) FROM pg_constraint WHERE conname = " +
                        "'fk_gl_account_daily_balance_account'",
                    Int::class.java,
                ),
                "replaced by fk_gl_account_daily_balance_account_currency",
            )
        }
    }

    @Test
    fun `a foreign row with a wrong line count is refused, naming account, branch and date`() {
        withScratch { scratch, migrate ->
            corrupt(scratch, seeded.usdAccount, DAY_2, "line_count = 3")

            assertRefused(migrate, "line_count", seeded.usdAccount, DAY_2)
            assertNothingOfV51Left(scratch)
        }
    }

    @Test
    fun `a foreign row with a wrong functional debit is refused`() {
        withScratch { scratch, migrate ->
            // Only debit_functional changed: the one column a defect in the functional build moves.
            corrupt(scratch, seeded.usdAccount, DAY_2, "debit_functional = 999")

            assertRefused(migrate, "debit_functional", seeded.usdAccount, DAY_2)
            assertNothingOfV51Left(scratch)
        }
    }

    @Test
    fun `a foreign row with a wrong functional credit is refused`() {
        withScratch { scratch, migrate ->
            corrupt(scratch, seeded.usdAccount, DAY_3, "credit_functional = 7000")

            assertRefused(migrate, "credit_functional", seeded.usdAccount, DAY_3)
        }
    }

    @Test
    fun `a foreign row with a wrong functional opening is refused`() {
        withScratch { scratch, migrate ->
            corrupt(scratch, seeded.usdAccount, DAY_3, "opening_signed_functional = 5")

            assertRefused(migrate, "opening_signed_functional", seeded.usdAccount, DAY_3)
        }
    }

    @Test
    fun `a foreign series with a day missing behind a later row is refused`() {
        withScratch { scratch, migrate ->
            // The middle day's row is gone: its functional opening on the third day still adds up
            // only if the second day netted to nothing, which a different rate can hide from the
            // functional figures and not from the own-currency ones.
            scratch.update(
                "DELETE FROM gl_account_daily_balance WHERE gl_account_id = ? AND posting_date = ?",
                seeded.usdAccount,
                DAY_2,
            )

            val message = refusal(migrate)
            assertTrue("have no gl_account_daily_balance row" in message, message)
            assertTrue("account ${seeded.usdAccount}" in message, message)
            assertTrue("posting date $DAY_2" in message, message)
            assertTrue("head office" in message, message)
        }
    }

    @Test
    fun `a drifted functional row is not refused, and drifts the same in both currencies`() {
        withScratch { scratch, migrate ->
            corrupt(scratch, seeded.liabilityAccount, DAY_2, "credit_functional = 999")

            migrate()

            val liability = rows(scratch, seeded.liabilityAccount)
            assertEquals(
                0,
                BigDecimal("999").compareTo(liability.last().creditAccountCurrency),
                "a functional row is wrong in both currencies together",
            )
        }
    }

    @Test
    fun `a projection row outside its organisation's base currency is refused`() {
        withScratch { scratch, migrate ->
            corrupt(scratch, seeded.liabilityAccount, DAY_1, "currency_code = 'USD'")

            val message = refusal(migrate)

            assertTrue("not in their organisation's base currency" in message, message)
        }
    }

    private fun assertRefused(
        migrate: () -> Unit,
        field: String,
        account: UUID,
        date: LocalDate,
    ) {
        val message = refusal(migrate)
        assertTrue("V51 refused" in message, message)
        assertTrue("account $account" in message, message)
        assertTrue("branch head office" in message, message)
        assertTrue("posting date $date" in message, message)
        assertTrue(field in message, "names the disagreeing field $field: $message")
        assertTrue("operator rebuild" in message, "says the remedy: $message")
    }

    private fun refusal(migrate: () -> Unit): String {
        val failure = assertFailsWith<FlywayException> { migrate() }
        return generateSequence<Throwable>(failure) { it.cause }.joinToString(" | ") {
            it.message.orEmpty()
        }
    }

    private fun assertNothingOfV51Left(scratch: JdbcTemplate) {
        assertEquals(
            0,
            scratch.queryForObject(
                "SELECT count(*) FROM information_schema.columns " +
                    "WHERE table_name = 'gl_account_daily_balance' " +
                    "AND column_name = 'account_currency_code'",
                Int::class.java,
            ),
            "one transaction: nothing of V51 is left behind",
        )
    }

    private fun corrupt(
        scratch: JdbcTemplate,
        account: UUID,
        date: LocalDate,
        assignment: String,
    ) {
        assertEquals(
            1,
            scratch.update(
                "UPDATE gl_account_daily_balance SET $assignment " +
                    "WHERE gl_account_id = ? AND posting_date = ?",
                account,
                date,
            ),
        )
    }

    private data class Row(
        val accountCurrency: String,
        val openingFunctional: BigDecimal,
        val creditFunctional: BigDecimal,
        val openingAccountCurrency: BigDecimal,
        val debitAccountCurrency: BigDecimal,
        val creditAccountCurrency: BigDecimal,
        val closingAccountCurrency: BigDecimal,
    )

    private fun rows(
        scratch: JdbcTemplate,
        account: UUID,
    ): List<Row> =
        scratch.query(
            """
            SELECT account_currency_code, opening_signed_functional, credit_functional,
                   opening_signed_account_currency, debit_account_currency,
                   credit_account_currency, closing_signed_account_currency
            FROM gl_account_daily_balance WHERE gl_account_id = ? ORDER BY posting_date
            """.trimIndent(),
            { rs, _ ->
                Row(
                    rs.getString(1).trim(),
                    rs.getBigDecimal(2),
                    rs.getBigDecimal(3),
                    rs.getBigDecimal(4),
                    rs.getBigDecimal(5),
                    rs.getBigDecimal(6),
                    rs.getBigDecimal(7),
                )
            },
            account,
        )

    /**
     * Runs [block] against a copy of the seeded V50 database, handing it the copy and a function
     * that migrates it to the latest version, as the server's superuser (the owner Flyway migrates
     * as).
     */
    private fun withScratch(block: (JdbcTemplate, () -> Unit) -> Unit) {
        val name = "v51_${uuidV7().toString().replace("-", "")}"
        SharedTestContainers.executeAsSuperuser("CREATE DATABASE $name TEMPLATE $template")
        val source = dataSource(name)
        try {
            block(JdbcTemplate(source)) { configured(source).target("latest").load().migrate() }
        } finally {
            SharedTestContainers.executeAsSuperuser("DROP DATABASE $name WITH (FORCE)")
        }
    }

    private fun dataSource(name: String): DriverManagerDataSource {
        val (user, password) = SharedTestContainers.superuser
        return DriverManagerDataSource(SharedTestContainers.jdbcUrl(name), user, password)
    }

    private fun configured(source: DriverManagerDataSource) =
        Flyway
            .configure()
            .configuration(flyway.configuration)
            .configuration(mapOf("flyway.postgresql.transactional.lock" to "false"))
            .dataSource(source)

    private data class Seeded(
        val organisationId: UUID,
        val periodId: UUID,
        val usdAccount: UUID,
        val liabilityAccount: UUID,
        val assetAccount: UUID,
    )

    private fun seedFiscalPeriod(scratch: JdbcTemplate): Pair<UUID, UUID> {
        val organisationId =
            scratch.queryForObject(
                """
                INSERT INTO organisation (
                    tenant_code, display_name, country_code, base_currency_code, timezone, status,
                    created_at, updated_at
                )
                VALUES (?, 'V51 tenant', 'KE', 'KES', 'Africa/Nairobi', 'ACTIVE', NOW(), NOW())
                RETURNING id
                """.trimIndent(),
                UUID::class.java,
                "v51-${uuidV7()}",
            )!!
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
        return organisationId to periodId
    }

    private fun seed(scratch: JdbcTemplate): Seeded {
        val (organisationId, periodId) = seedFiscalPeriod(scratch)
        val usd = account(scratch, organisationId, "1020", "ASSET", "USD")
        val asset = account(scratch, organisationId, "1010", "ASSET", "KES")
        val liability = account(scratch, organisationId, "2010", "LIABILITY", "KES")

        // Day 1: Dr USD 100.00 at 129.5 (12950), Cr liability 12950.
        journal(scratch, organisationId, periodId, 1, DAY_1) {
            line(1, DEBIT, usd, "USD", "100", "12950", "129.5")
            line(2, CREDIT, liability, "KES", "12950", "12950", "1")
        }
        // Day 2: Dr USD 100.00 at 130 (13000), Cr liability 13000.
        journal(scratch, organisationId, periodId, 2, DAY_2) {
            line(1, DEBIT, usd, "USD", "100", "13000", "130")
            line(2, CREDIT, liability, "KES", "13000", "13000", "1")
        }
        // Day 3: Cr USD 60.00 at 129 (7740), Dr asset 7740.
        journal(scratch, organisationId, periodId, 3, DAY_3) {
            line(1, DEBIT, asset, "KES", "7740", "7740", "1")
            line(2, CREDIT, usd, "USD", "60", "7740", "129")
        }

        balance(scratch, organisationId, usd, DAY_1, "0", "12950", "0", 1)
        balance(scratch, organisationId, usd, DAY_2, "12950", "13000", "0", 1)
        balance(scratch, organisationId, usd, DAY_3, "25950", "0", "7740", 1)
        balance(scratch, organisationId, liability, DAY_1, "0", "0", "12950", 1)
        balance(scratch, organisationId, liability, DAY_2, "-12950", "0", "13000", 1)
        balance(scratch, organisationId, asset, DAY_3, "0", "7740", "0", 1)
        return Seeded(organisationId, periodId, usd, liability, asset)
    }

    private fun account(
        scratch: JdbcTemplate,
        organisationId: UUID,
        code: String,
        accountClass: String,
        currency: String,
    ): UUID =
        scratch.queryForObject(
            """
            INSERT INTO gl_account (
                organisation_id, account_code, account_name, account_class, account_usage,
                manual_posting_allowed, status, currency_code, created_at, updated_at
            )
            VALUES (?, ?, ?, ?, 'POSTABLE', TRUE, 'ACTIVE', ?, NOW(), NOW())
            RETURNING id
            """.trimIndent(),
            UUID::class.java,
            organisationId,
            code,
            "Account $code",
            accountClass,
            currency,
        )!!

    @Suppress("LongParameterList")
    private fun balance(
        scratch: JdbcTemplate,
        organisationId: UUID,
        account: UUID,
        date: LocalDate,
        opening: String,
        debit: String,
        credit: String,
        lines: Int,
        branchId: UUID? = null,
    ) = scratch.update(
        """
        INSERT INTO gl_account_daily_balance (
            organisation_id, gl_account_id, branch_id, currency_code, posting_date,
            opening_signed_functional, debit_functional, credit_functional, line_count, built_at,
            built_for_business_date
        )
        VALUES (?, ?, ?, 'KES', ?, ?::numeric, ?::numeric, ?::numeric, ?, NOW(), ?)
        """.trimIndent(),
        organisationId,
        account,
        branchId,
        date,
        opening,
        debit,
        credit,
        lines,
        date,
    )

    /** Collects the lines of one two-line journal, so header and lines commit together (V46). */
    private class Lines {
        val rows = mutableListOf<List<Any>>()

        @Suppress("LongParameterList")
        fun line(
            number: Int,
            direction: String,
            account: UUID,
            currency: String,
            amount: String,
            functional: String,
            rate: String,
        ) {
            rows += listOf(number, direction, account, currency, amount, functional, rate)
        }
    }

    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    private fun journal(
        scratch: JdbcTemplate,
        organisationId: UUID,
        periodId: UUID,
        number: Long,
        date: LocalDate,
        branchId: UUID? = null,
        build: Lines.() -> Unit,
    ) {
        val collected = Lines().apply(build).rows
        val total = collected.filter { it[1] == DEBIT }.sumOf { BigDecimal(it[5] as String) }
        TransactionTemplate(DataSourceTransactionManager(requireNotNull(scratch.dataSource)))
            .executeWithoutResult {
                val requestId = postingRequest(scratch, organisationId, number, date)
                val entryId =
                    journalEntry(
                        scratch,
                        organisationId,
                        requestId,
                        periodId,
                        number,
                        date,
                        total,
                        branchId,
                    )
                collected.forEach { line ->
                    scratch.update(
                        """
                        INSERT INTO journal_line (
                            organisation_id, journal_entry_id, line_number, entry_line_count,
                            gl_account_id, fiscal_period_id, posting_date, direction,
                            currency_code, amount, functional_currency_code, functional_amount,
                            exchange_rate, source_module, created_at, branch_id
                        )
                        VALUES (?, ?, ?, 2, ?, ?, ?, ?, ?, ?::numeric, 'KES', ?::numeric,
                                ?::numeric, 'savings', NOW(), ?)
                        """.trimIndent(),
                        organisationId,
                        entryId,
                        line[0],
                        line[2],
                        periodId,
                        date,
                        line[1],
                        line[3],
                        line[4],
                        line[5],
                        line[6],
                        branchId,
                    )
                }
            }
    }

    private fun branch(scratch: JdbcTemplate): UUID =
        scratch.queryForObject(
            """
            INSERT INTO branch (
                organisation_id, branch_code, branch_name, branch_type, status, timezone,
                created_at, updated_at
            )
            VALUES (?, 'B001', 'Branch B001', 'HEAD_OFFICE', 'ACTIVE', 'Africa/Nairobi', NOW(),
                    NOW())
            RETURNING id
            """.trimIndent(),
            UUID::class.java,
            seeded.organisationId,
        )!!

    /** Each own-currency row as branch ("B" or "-" for none), date, opening, debit, credit. */
    private fun ownCurrencySeries(
        scratch: JdbcTemplate,
        account: UUID,
        branch: UUID,
    ): List<List<String>> =
        scratch.query(
            """
            SELECT CASE WHEN branch_id IS NULL THEN '-' ELSE 'B' END,
                   posting_date::text, opening_signed_account_currency,
                   debit_account_currency, credit_account_currency
            FROM gl_account_daily_balance
            WHERE gl_account_id = ? AND (branch_id IS NULL OR branch_id = ?)
            ORDER BY (branch_id IS NULL), posting_date
            """.trimIndent(),
            { rs, _ ->
                listOf(
                    rs.getString(1),
                    rs.getString(2),
                    rs.getBigDecimal(3).stripTrailingZeros().toPlainString(),
                    rs.getBigDecimal(4).stripTrailingZeros().toPlainString(),
                    rs.getBigDecimal(5).stripTrailingZeros().toPlainString(),
                )
            },
            account,
            branch,
        )

    private fun postingRequest(
        scratch: JdbcTemplate,
        organisationId: UUID,
        number: Long,
        date: LocalDate,
    ): UUID =
        scratch.queryForObject(
            """
            INSERT INTO posting_request (
                organisation_id, source_module, source_entity_type, source_entity_id,
                source_reference, event_code, request_fingerprint, business_date,
                transaction_date, value_date, posting_date, currency_code, status,
                posted_at, created_at, updated_at
            )
            VALUES (?, 'savings', 'SAVINGS_DEPOSIT', ?, ?, 'SAVINGS_DEPOSIT', ?, ?, ?,
                    ?, ?, 'KES', 'POSTED', NOW(), NOW(), NOW())
            RETURNING id
            """.trimIndent(),
            UUID::class.java,
            organisationId,
            uuidV7(),
            "v51-journal-$number",
            VALID_FINGERPRINT,
            date,
            date,
            date,
            date,
        )!!

    @Suppress("LongParameterList")
    private fun journalEntry(
        scratch: JdbcTemplate,
        organisationId: UUID,
        requestId: UUID,
        periodId: UUID,
        number: Long,
        date: LocalDate,
        total: BigDecimal,
        branchId: UUID?,
    ): UUID =
        scratch.queryForObject(
            """
            INSERT INTO journal_entry (
                organisation_id, posting_request_id, fiscal_period_id, entry_number, branch_id,
                entry_type, business_date, transaction_date, value_date, posting_date,
                currency_code, functional_currency_code, total_debit_functional,
                total_credit_functional, line_count, posted_at, created_at
            )
            VALUES (?, ?, ?, ?, ?, 'STANDARD', ?, ?, ?, ?, 'KES', 'KES', ?, ?, 2, NOW(),
                    NOW())
            RETURNING id
            """.trimIndent(),
            UUID::class.java,
            organisationId,
            requestId,
            periodId,
            number,
            branchId,
            date,
            date,
            date,
            date,
            total,
            total,
        )!!

    private companion object {
        const val DEBIT = "DEBIT"
        const val CREDIT = "CREDIT"
        val DAY_1: LocalDate = LocalDate.of(2026, 8, 10)
        val DAY_2: LocalDate = LocalDate.of(2026, 8, 11)
        val DAY_3: LocalDate = LocalDate.of(2026, 8, 12)
    }
}
