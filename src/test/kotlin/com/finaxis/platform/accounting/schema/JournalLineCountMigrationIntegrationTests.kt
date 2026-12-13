package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.PERIOD_DAY
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.VALID_FINGERPRINT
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
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * `V50`'s backfill and its fail-closed pre-condition (#419, ADR 0052), proved on a scratch database
 * migrated to `V49`, seeded with the rows an upgraded installation holds, and then migrated to the
 * latest version with the application's own Flyway configuration, as the owner. `V50` is not
 * re-runnable, so the file cannot be run a second time on the shared schema; the constraints it
 * leaves are `JournalLineCountConstraintIntegrationTests`'.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class JournalLineCountMigrationIntegrationTests(
    private val flyway: Flyway,
) {
    @Test
    fun `every line takes its header's declared count and the append trigger is dropped`() {
        withDatabaseAt("49") { scratch, migrate ->
            val organisationId = scratchOrganisation(scratch)
            val ledger = scratchLedger(scratch, organisationId)
            val journal = scratchJournal(scratch, organisationId, ledger, numbers = listOf(1, 2))
            assertEquals(1, triggerCount(scratch), "V13's trigger is installed before V50")

            migrate()

            assertEquals(
                listOf(2, 2),
                scratch.queryForList(
                    "SELECT entry_line_count FROM journal_line WHERE journal_entry_id = ? " +
                        "ORDER BY line_number",
                    Int::class.java,
                    journal,
                ),
            )
            assertEquals(0, triggerCount(scratch), "journal_line carries no trigger after V50")
            assertEquals(
                0,
                scratch.queryForObject(
                    "SELECT count(*) FROM pg_proc WHERE proname = 'fn_journal_line_append_guard'",
                    Int::class.java,
                ),
            )
            assertEquals(
                "NO",
                scratch.queryForObject(
                    "SELECT is_nullable FROM information_schema.columns " +
                        "WHERE table_name = 'journal_line' AND column_name = 'entry_line_count'",
                    String::class.java,
                ),
            )
        }
    }

    @Test
    fun `the migration refuses, naming the first line, one numbered above its header's count`() {
        withDatabaseAt("49") { scratch, migrate ->
            val organisationId = scratchOrganisation(scratch)
            val ledger = scratchLedger(scratch, organisationId)
            // Two lines under a header declaring two, numbered 1 and 5: the count of lines agrees
            // (V13 and V46 accept it) and the numbering does not.
            scratchJournal(scratch, organisationId, ledger, numbers = listOf(1, 5))
            val offending =
                scratch.queryForObject(
                    "SELECT id FROM journal_line WHERE line_number = 5",
                    UUID::class.java,
                )

            val failure = assertFailsWith<FlywayException> { migrate() }

            val message =
                generateSequence<Throwable>(failure) { it.cause }.joinToString(" | ") {
                    it.message.orEmpty()
                }
            assertTrue("1 journal_line row(s) are numbered above" in message, message)
            assertTrue("journal_line $offending, numbered 5" in message, message)
            assertEquals(
                0,
                scratch.queryForObject(
                    "SELECT count(*) FROM information_schema.columns " +
                        "WHERE table_name = 'journal_line' AND column_name = 'entry_line_count'",
                    Int::class.java,
                ),
                "one transaction: nothing of V50 is left behind",
            )
            assertEquals(1, triggerCount(scratch), "and V13's trigger is still installed")
        }
    }

    private fun triggerCount(scratch: JdbcTemplate): Int =
        scratch.queryForObject(
            "SELECT count(*) FROM pg_trigger WHERE tgrelid = 'public.journal_line'::regclass " +
                "AND NOT tgisinternal",
            Int::class.java,
        )!!

    /**
     * Runs [block] against a scratch database migrated to [version] with the application's own
     * Flyway configuration, handing it the database and a function that migrates it to the latest
     * version. As the server's superuser, the owner Flyway migrates as.
     */
    private fun withDatabaseAt(
        version: String,
        block: (JdbcTemplate, () -> Unit) -> Unit,
    ) {
        val name = "v50_${uuidV7().toString().replace("-", "")}"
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
            VALUES (?, 'V50 tenant', 'KE', 'KES', 'Africa/Nairobi', 'ACTIVE', NOW(), NOW())
            RETURNING id
            """.trimIndent(),
            UUID::class.java,
            "v50-${uuidV7()}",
        )!!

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
            debitAccountId = scratchAccount(scratch, organisationId, "1010", "ASSET"),
            creditAccountId = scratchAccount(scratch, organisationId, "2010", "LIABILITY"),
        )
    }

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
            VALUES (?, ?, ?, ?, 'POSTABLE', TRUE, 'ACTIVE', 'KES', NOW(), NOW())
            RETURNING id
            """.trimIndent(),
            UUID::class.java,
            organisationId,
            code,
            "Account $code",
            accountClass,
        )!!

    /**
     * Commits one balanced KES journal declaring two lines, whose lines carry [numbers], and
     * returns the header's id: header and lines in one transaction, as `V46` requires.
     */
    private fun scratchJournal(
        scratch: JdbcTemplate,
        organisationId: UUID,
        ledger: ScratchLedger,
        numbers: List<Int>,
    ): UUID =
        requireNotNull(
            TransactionTemplate(DataSourceTransactionManager(requireNotNull(scratch.dataSource)))
                .execute {
                    val requestId = insertRequest(scratch, organisationId)
                    val entryId = insertEntry(scratch, organisationId, ledger.periodId, requestId)
                    numbers.forEachIndexed { index, number ->
                        insertLine(
                            scratch,
                            organisationId,
                            entryId,
                            ledger.periodId,
                            number,
                            if (index == 0) {
                                "DEBIT" to ledger.debitAccountId
                            } else {
                                "CREDIT" to ledger.creditAccountId
                            },
                        )
                    }
                    entryId
                },
        )

    private fun insertRequest(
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
            VALUES (?, 'savings', 'SAVINGS_DEPOSIT', ?, 'v50-journal', 'SAVINGS_DEPOSIT', ?,
                    ?, ?, ?, ?, 'KES', 'POSTED', NOW(), NOW(), NOW())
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

    private fun insertEntry(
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
            VALUES (?, ?, ?, 1, 'STANDARD', ?, ?, ?, ?, 'KES', 'KES', 100, 100, 2, NOW(), NOW())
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

    @Suppress("LongParameterList")
    private fun insertLine(
        scratch: JdbcTemplate,
        organisationId: UUID,
        entryId: UUID,
        periodId: UUID,
        number: Int,
        side: Pair<String, UUID>,
    ) = scratch.update(
        """
        INSERT INTO journal_line (
            organisation_id, journal_entry_id, line_number, gl_account_id, fiscal_period_id,
            posting_date, direction, currency_code, amount, functional_currency_code,
            functional_amount, exchange_rate, source_module, created_at
        )
        VALUES (?, ?, ?, ?, ?, ?, ?, 'KES', 100, 'KES', 100, 1, 'savings', NOW())
        """.trimIndent(),
        organisationId,
        entryId,
        number,
        side.second,
        periodId,
        PERIOD_DAY,
        side.first,
    )
}
