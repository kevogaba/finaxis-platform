package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.ledger.JournalLineDimensions
import com.finaxis.platform.accounting.application.ledger.JournalStore
import com.finaxis.platform.accounting.application.reconciliation.JournalIntegrityStore
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.PERIOD_DAY
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Tenant
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The three readers of a journal against its lines - the engine's verification read, the scheduled
 * proof and the operator query - over journals that mix currencies (#122, ADR 0050 decision 7).
 *
 * A header in the functional currency admits lines in any currency, so a mixed journal must read as
 * sound to all three; a header in a foreign currency admits only its own, and since `V48` the
 * agreement key no longer carries the currency, so a stray line under it commits and only the
 * readers can find it. Each case is a pair: the sound journals come back empty, and the planted
 * one comes back as exactly itself.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class MultiCurrencyJournalProofIntegrationTests(
    private val dsl: DSLContext,
    private val journals: JournalStore,
    private val integrity: JournalIntegrityStore,
    private val database: IsolatedPostgresDatabase,
    jdbcTemplate: JdbcTemplate,
) {
    private val fixture = JournalSchemaFixture(dsl)
    private val operator = JournalProofQueries(NamedParameterJdbcTemplate(jdbcTemplate))

    @Test
    fun `mixed and wholly foreign journals are sound, a foreign header's stray line is reported`() {
        val tenant = fixture.createTenant("proof-multi-currency")
        val usdDebit = fixture.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        val usdCredit = fixture.insertAccount(tenant.organisationId, "2020", "LIABILITY", "USD")

        // 100.00 USD at 129.5 against 12950.00 KES, under a KES header.
        val mixed =
            journal(tenant, headerCurrency = "KES") { journalId ->
                usdLine(tenant, journalId, 1, usdDebit, "DEBIT")
                kesLine(tenant, journalId, 2, tenant.creditAccountId, "CREDIT")
            }
        // Both lines USD, under a USD header.
        val foreign =
            journal(tenant, headerCurrency = "USD") { journalId ->
                usdLine(tenant, journalId, 1, usdDebit, "DEBIT")
                usdLine(tenant, journalId, 2, usdCredit, "CREDIT")
            }
        // A USD header with a KES line: balanced in functional terms, so `V46` lets it commit, and
        // outside the header's currency, which only the readers see.
        val stray =
            journal(tenant, headerCurrency = "USD") { journalId ->
                usdLine(tenant, journalId, 1, usdDebit, "DEBIT")
                kesLine(tenant, journalId, 2, tenant.creditAccountId, "CREDIT")
            }

        val operatorRows =
            operator
                .headerVersusLines(tenant.organisationId, MONTH_START, MONTH_END)
                .associateBy { it["journal_entry_id"] as UUID }
        assertEquals(setOf(stray), operatorRows.keys, "the stray journal, only")
        assertEquals(1L, operatorRows.getValue(stray)["divergent_lines"])

        val scheduled =
            integrity.headerVersusLines(
                tenant.organisationId,
                MONTH_START,
                MONTH_END,
                10,
            )
        assertEquals(listOf(stray), scheduled.map { it.journalEntryId })
        assertEquals(1, scheduled.single().divergentLines)

        assertEquals(0, verificationRead(tenant, mixed, "KES").divergentLines.currency)
        assertEquals(0, verificationRead(tenant, foreign, "USD").divergentLines.currency)
        val strayTotals = verificationRead(tenant, stray, "USD")
        assertEquals(1, strayTotals.divergentLines.currency)
        assertEquals(0, FUNCTIONAL_TOTAL.compareTo(strayTotals.debitFunctional))
        assertEquals(0, FUNCTIONAL_TOTAL.compareTo(strayTotals.creditFunctional))
    }

    @Test
    fun `a mixed journal whose functional amounts do not sum to its header is still reported`() {
        val tenant = fixture.createTenant("proof-multi-currency-drift")
        val usdDebit = fixture.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        val sound =
            journal(tenant, headerCurrency = "KES") { journalId ->
                usdLine(tenant, journalId, 1, usdDebit, "DEBIT")
                kesLine(tenant, journalId, 2, tenant.creditAccountId, "CREDIT")
            }
        // The USD line's functional amount is a cent short of the header: planted with the
        // triggers off, because `V46` refuses it at commit.
        val drifted =
            JournalSchemaFixture.plantBypassingTriggers(database.ownerDsl) { planter ->
                val journalId =
                    planter.insertJournalEntry(
                        tenant,
                        totalDebit = FUNCTIONAL_TOTAL,
                        totalCredit = FUNCTIONAL_TOTAL,
                    )
                planter.insertJournalLine(
                    tenant,
                    journalId,
                    lineNumber = 1,
                    glAccountId = usdDebit,
                    amount = USD_AMOUNT,
                    functionalAmount = FUNCTIONAL_TOTAL - BigDecimal("0.01"),
                    exchangeRate = RATE,
                    currencyCode = "USD",
                )
                planter.insertJournalLine(
                    tenant,
                    journalId,
                    lineNumber = 2,
                    glAccountId = tenant.creditAccountId,
                    direction = "CREDIT",
                    amount = FUNCTIONAL_TOTAL,
                )
                journalId
            }

        val rows = operator.headerVersusLines(tenant.organisationId, MONTH_START, MONTH_END)
        assertEquals(listOf(drifted), rows.map { it["journal_entry_id"] })
        assertEquals(
            0,
            (
                FUNCTIONAL_TOTAL -
                    BigDecimal(
                        "0.01",
                    )
            ).compareTo(rows.single()["lines_debit"] as BigDecimal),
            "the functional amounts are summed, never the transaction amounts",
        )
        assertEquals(0, verificationRead(tenant, sound, "KES").divergentLines.currency)
    }

    private fun verificationRead(
        tenant: Tenant,
        journalId: UUID,
        headerCurrency: String,
    ) = journals.sumLines(
        tenant.organisationId,
        journalId,
        JournalLineDimensions(
            branchId = tenant.branchId,
            fiscalPeriodId = tenant.fiscalPeriodId,
            postingDate = PERIOD_DAY,
            currencyCode = headerCurrency,
            functionalCurrencyCode = "KES",
        ),
    )

    /** A two-line journal of 12950.00 KES a side, header and lines in one transaction. */
    private fun journal(
        tenant: Tenant,
        headerCurrency: String,
        lines: JournalSchemaFixture.(UUID) -> Unit,
    ): UUID =
        fixture.inTransaction { journal ->
            val journalId =
                journal.insertJournalEntry(
                    tenant,
                    totalDebit = FUNCTIONAL_TOTAL,
                    totalCredit = FUNCTIONAL_TOTAL,
                    currencyCode = headerCurrency,
                )
            journal.lines(journalId)
            journalId
        }

    private fun JournalSchemaFixture.usdLine(
        tenant: Tenant,
        journalId: UUID,
        lineNumber: Int,
        account: UUID,
        direction: String,
    ) = insertJournalLine(
        tenant,
        journalId,
        lineNumber = lineNumber,
        glAccountId = account,
        direction = direction,
        amount = USD_AMOUNT,
        functionalAmount = FUNCTIONAL_TOTAL,
        exchangeRate = RATE,
        currencyCode = "USD",
    )

    private fun JournalSchemaFixture.kesLine(
        tenant: Tenant,
        journalId: UUID,
        lineNumber: Int,
        account: UUID,
        direction: String,
    ) = insertJournalLine(
        tenant,
        journalId,
        lineNumber = lineNumber,
        glAccountId = account,
        direction = direction,
        amount = FUNCTIONAL_TOTAL,
    )

    private companion object {
        val USD_AMOUNT: BigDecimal = BigDecimal("100.000000")
        val RATE: BigDecimal = BigDecimal("129.5")
        val FUNCTIONAL_TOTAL: BigDecimal = BigDecimal("12950.000000")

        val MONTH_START: LocalDate = PERIOD_DAY.withDayOfMonth(1)
        val MONTH_END: LocalDate = PERIOD_DAY.withDayOfMonth(PERIOD_DAY.lengthOfMonth())
    }
}
