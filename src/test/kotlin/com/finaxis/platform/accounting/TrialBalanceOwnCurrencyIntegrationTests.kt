package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.balances.DailyBalanceProjectionService
import com.finaxis.platform.accounting.application.reporting.LedgerReportingService
import com.finaxis.platform.accounting.application.reporting.TrialBalance
import com.finaxis.platform.accounting.application.reporting.TrialBalanceQuery
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.ForeignCurrencyJournals
import com.finaxis.platform.accounting.support.ReportReaderFixture
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The trial balance in each account's own currency (#443, ADR 0053 decisions 4, 8 and 13), proved
 * against PostgreSQL: a foreign account's opening from the checkpoint plus a delta of `amount`, its
 * movements in the window, the dormancy rule, and totals that stay functional.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class TrialBalanceOwnCurrencyIntegrationTests(
    private val dsl: DSLContext,
    private val reports: LedgerReportingService,
    private val projection: DailyBalanceProjectionService,
) {
    private val fixture = JournalSchemaFixture(dsl)
    private val readers = ReportReaderFixture(dsl)
    private val foreign = ForeignCurrencyJournals(fixture)

    @Test
    fun `a foreign account is shown in its own currency beside its functional figures`() {
        val tenant = fixture.createTenant("tb-own-movement")
        val actor = readers.reader(tenant.organisationId, "own-movement")
        val usd = fixture.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        foreign.post(tenant, usd, "100", "129.5", OPENING_DAY)
        projection.settleDay(tenant.organisationId, OPENING_DAY)
        // Recorded after the build, dated behind the window: the opening reads it from the delta.
        foreign.post(tenant, usd, "25", "131", REPORT_DAY, OPENING_DAY)
        foreign.post(tenant, usd, "10", "130", REPORT_DAY)
        foreign.post(tenant, usd, "4", "130.5", REPORT_DAY, direction = "CREDIT")

        val balance = trialBalance(tenant, actor, null)

        assertEquals("KES", balance.functionalCurrencyCode)
        val line = balance.lines.single { it.accountId == usd }
        assertEquals("USD", line.accountCurrencyCode)
        assertAmount("16225", line.openingSigned)
        assertAmount("125", line.accountCurrencyOpeningSigned)
        assertAmount("1300", line.debitMovement)
        assertAmount("10", line.accountCurrencyDebitMovement)
        assertAmount("522", line.creditMovement)
        assertAmount("4", line.accountCurrencyCreditMovement)
        assertAmount("17003", line.closingSigned)
        assertAmount("131", line.accountCurrencyClosingSigned)
        val cash = balance.lines.single { it.accountId == tenant.creditAccountId }
        assertEquals("KES", cash.accountCurrencyCode)
        assertAmount(cash.closingSigned.toPlainString(), cash.accountCurrencyClosingSigned)
        assertAmount(cash.openingSigned.toPlainString(), cash.accountCurrencyOpeningSigned)
        assertTrue(balance.balanced)
    }

    @Test
    fun `a foreign line with a zero functional balance is shown and the totals are unchanged`() {
        val tenant = fixture.createTenant("tb-own-zero-functional")
        val actor = readers.reader(tenant.organisationId, "own-zero")
        val usd = fixture.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        // 12950 in and 12950 out functionally, but 100 USD in and only 99.6 USD out.
        foreign.post(tenant, usd, "100", "129.5", OPENING_DAY)
        foreign.post(
            tenant,
            usd,
            "99.6",
            "130.02008",
            OPENING_DAY,
            direction = "CREDIT",
            functionalAmount = "12950",
        )
        postFunctional(tenant, OPENING_DAY, "100")
        projection.settleDay(tenant.organisationId, OPENING_DAY)

        val balance = trialBalance(tenant, actor, null)

        val line = balance.lines.single { it.accountId == usd }
        assertAmount("0", line.openingSigned)
        assertAmount("0.4", line.accountCurrencyOpeningSigned)
        assertAmount("0.4", line.accountCurrencyClosingSigned)
        assertAmount("0", line.closingSigned)
        assertAmount("100", balance.totalDebit)
        assertAmount("100", balance.totalCredit)
        assertEquals(3, balance.lines.size, "the foreign line, and the two functional accounts")
    }

    @Test
    fun `a branch's trial balance counts that branch's own-currency lines only`() {
        val tenant = fixture.createTenant("tb-own-branch")
        val actor = readers.reader(tenant.organisationId, "own-branch")
        val other = fixture.insertBranch(tenant.organisationId, "BR2")
        val usd = fixture.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        foreign.post(tenant, usd, "100", "129.5", OPENING_DAY)
        foreign.post(tenant, usd, "30", "129.5", OPENING_DAY, branchId = other)
        foreign.post(tenant, usd, "20", "130", OPENING_DAY, branchId = null)
        projection.settleDay(tenant.organisationId, OPENING_DAY)
        // Recorded after the build, dated behind the window and into the second branch: its
        // opening reads it from the branch's own-currency delta, not from a checkpoint.
        foreign.post(tenant, usd, "5", "130", REPORT_DAY, OPENING_DAY, branchId = other)
        foreign.post(tenant, usd, "10", "130", REPORT_DAY)
        foreign.post(tenant, usd, "6", "130", REPORT_DAY, branchId = other)

        val whole = trialBalance(tenant, actor, null).lines.single { it.accountId == usd }
        val first =
            trialBalance(
                tenant,
                actor,
                tenant.branchId,
            ).lines.single { it.accountId == usd }
        val second = trialBalance(tenant, actor, other).lines.single { it.accountId == usd }

        assertAmount("155", whole.accountCurrencyOpeningSigned)
        assertAmount("16", whole.accountCurrencyDebitMovement)
        assertAmount("100", first.accountCurrencyOpeningSigned)
        assertAmount("10", first.accountCurrencyDebitMovement)
        assertAmount("35", second.accountCurrencyOpeningSigned)
        assertAmount("6", second.accountCurrencyDebitMovement)
    }

    private fun trialBalance(
        tenant: JournalSchemaFixture.Tenant,
        actor: UUID,
        branchId: UUID?,
    ): TrialBalance =
        reports.trialBalance(
            TrialBalanceQuery(
                organisationId = tenant.organisationId,
                actorId = actor,
                branchId = branchId,
                fromDate = REPORT_DAY,
                toDate = REPORT_DAY,
            ),
        )

    private fun assertAmount(
        expected: String,
        actual: BigDecimal,
    ) = assertEquals(0, BigDecimal(expected).compareTo(actual), "expected $expected, got $actual")

    private fun postFunctional(
        tenant: JournalSchemaFixture.Tenant,
        postingDate: LocalDate,
        amount: String,
    ) {
        val money = BigDecimal(amount)
        fixture.inTransaction { journal ->
            val entryId =
                journal.insertJournalEntry(
                    tenant,
                    totalDebit = money,
                    totalCredit = money,
                    businessDate = postingDate,
                    postingDate = postingDate,
                )
            journal.insertJournalLine(
                tenant,
                entryId,
                lineNumber = 1,
                direction = "DEBIT",
                amount = money,
                postingDate = postingDate,
            )
            journal.insertJournalLine(
                tenant,
                entryId,
                lineNumber = 2,
                glAccountId = tenant.creditAccountId,
                direction = "CREDIT",
                amount = money,
                postingDate = postingDate,
            )
        }
    }

    private companion object {
        val OPENING_DAY: LocalDate = JournalSchemaFixture.PERIOD_DAY
        val REPORT_DAY: LocalDate = JournalSchemaFixture.PERIOD_DAY.plusDays(1)
    }
}
