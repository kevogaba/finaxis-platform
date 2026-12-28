package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.balances.DailyBalanceProjectionService
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.reporting.AccountLedgerPage
import com.finaxis.platform.accounting.application.reporting.AccountLedgerQuery
import com.finaxis.platform.accounting.application.reporting.LedgerReportingService
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.ForeignCurrencyJournals
import com.finaxis.platform.accounting.support.ReportReaderFixture
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The account ledger in the account's own currency, beside the functional figures (#443, ADR 0053
 * decisions 4, 8 and 10), proved against PostgreSQL through the service.
 *
 * A foreign account is walked across pages with a line backdated onto a projected day: its opening
 * is a checkpoint plus a delta in **both** currencies, each page opens where the last one closed in
 * both (the cursor seals the own-currency balance too), and every running balance equals a sum
 * taken straight off `journal_line`. The rates differ between lines on purpose, so a figure that
 * was a rate applied to the other one could not pass.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class LedgerOwnCurrencyIntegrationTests(
    private val dsl: DSLContext,
    private val reports: LedgerReportingService,
    private val projection: DailyBalanceProjectionService,
) {
    private val fixture = JournalSchemaFixture(dsl)
    private val readers = ReportReaderFixture(dsl)
    private val foreign = ForeignCurrencyJournals(fixture)

    @Test
    fun `a foreign account is walked across pages with both running balances sealed`() {
        val tenant = fixture.createTenant("ledger-own-walk")
        val actor = readers.reader(tenant.organisationId, "own-walk")
        val usd = fixture.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        foreign.post(tenant, usd, "100", "129.5", OPENING_DAY)
        projection.settleDay(tenant.organisationId, OPENING_DAY)
        // Recorded after the build, dated behind the window: in neither checkpoint, so the
        // opening of both currencies reads it from the delta.
        foreign.post(tenant, usd, "25", "131", REPORT_DAY, OPENING_DAY)
        listOf(
            Triple("10", "130", "DEBIT"),
            Triple("4", "130.5", "CREDIT"),
            Triple("7", "131", "DEBIT"),
            Triple("3", "129", "DEBIT"),
            Triple("1", "132", "CREDIT"),
        ).forEach { (amount, rate, direction) ->
            foreign.post(tenant, usd, amount, rate, REPORT_DAY, direction = direction)
        }

        val pages = mutableListOf<AccountLedgerPage>()
        var page = ledger(tenant, actor, usd, null)
        while (true) {
            pages += page
            page = ledger(tenant, actor, usd, page.nextCursor ?: break)
        }

        assertEquals(3, pages.size, "five lines, two to a page")
        assertEquals("KES", pages.first().functionalCurrencyCode)
        assertEquals("USD", pages.first().account.currencyCode)
        assertAmount(BigDecimal("125"), pages.first().accountCurrencyOpeningSigned)
        assertAmount(BigDecimal("16225"), pages.first().openingSigned)
        pages.zipWithNext().forEach { (previous, next) ->
            assertAmount(previous.closingSigned, next.openingSigned)
            assertAmount(previous.accountCurrencyClosingSigned, next.accountCurrencyOpeningSigned)
        }
        var ownTotal = pages.first().accountCurrencyOpeningSigned
        var functionalTotal = pages.first().openingSigned
        pages.flatMap { it.movements }.forEach { line ->
            ownTotal = ownTotal.add(line.accountCurrencyDebit).subtract(line.accountCurrencyCredit)
            functionalTotal = functionalTotal.add(line.debit).subtract(line.credit)
            assertAmount(ownTotal, line.accountCurrencyRunningBalanceSigned)
            assertAmount(functionalTotal, line.runningBalanceSigned)
        }
        assertAmount(BigDecimal("140"), pages.last().accountCurrencyClosingSigned)
        assertAmount(ownOracle(tenant, usd, REPORT_DAY), pages.last().accountCurrencyClosingSigned)
        assertAmount(functionalOracle(tenant, usd, REPORT_DAY), pages.last().closingSigned)
        assertNotEquals(
            0,
            pages.last().closingSigned.compareTo(pages.last().accountCurrencyClosingSigned),
            "the two currencies are not the same number",
        )
        assertNull(pages.last().nextCursor)
    }

    @Test
    fun `a foreign line recorded behind the cursor refuses the next page as stale`() {
        val tenant = fixture.createTenant("ledger-own-stale")
        val actor = readers.reader(tenant.organisationId, "own-stale")
        val usd = fixture.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        foreign.post(tenant, usd, "100", "129.5", OPENING_DAY)
        listOf("10", "4", "7").forEach { foreign.post(tenant, usd, it, "130", REPORT_DAY) }
        val first = ledger(tenant, actor, usd, null, from = OPENING_DAY)
        val cursor = assertNotNull(first.nextCursor)

        // Dated on a day the walk already served, recorded after it began: it sorts before the
        // cursor, so no later page could reach it and the own-currency balance would be short.
        foreign.post(tenant, usd, "25", "131", REPORT_DAY, OPENING_DAY)

        val failure =
            assertFailsWith<InvalidOperationException> {
                ledger(tenant, actor, usd, cursor, from = OPENING_DAY)
            }
        assertEquals(PostingErrorCodes.REPORT_CURSOR_STALE, failure.code)
    }

    @Test
    fun `a functional account's own-currency figures equal its functional ones`() {
        val tenant = fixture.createTenant("ledger-own-functional")
        val actor = readers.reader(tenant.organisationId, "own-functional")
        postFunctional(tenant, OPENING_DAY, "100")
        projection.settleDay(tenant.organisationId, OPENING_DAY)
        postFunctional(tenant, REPORT_DAY, "12.5")
        postFunctional(tenant, REPORT_DAY, "7")

        val page = ledger(tenant, actor, tenant.debitAccountId, null, size = 10)

        assertEquals("KES", page.functionalCurrencyCode)
        assertEquals("KES", page.account.currencyCode, "a functional account says so, too")
        assertAmount(page.openingSigned, page.accountCurrencyOpeningSigned)
        assertAmount(page.closingSigned, page.accountCurrencyClosingSigned)
        page.movements.forEach {
            assertAmount(it.debit, it.accountCurrencyDebit)
            assertAmount(it.credit, it.accountCurrencyCredit)
            assertAmount(it.runningBalanceSigned, it.accountCurrencyRunningBalanceSigned)
        }
        assertAmount(BigDecimal("119.5"), page.accountCurrencyClosingSigned)
    }

    private fun assertAmount(
        expected: BigDecimal,
        actual: BigDecimal,
    ) = assertEquals(0, expected.compareTo(actual), "expected $expected, got $actual")

    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    private fun ledger(
        tenant: JournalSchemaFixture.Tenant,
        actor: UUID,
        account: UUID,
        cursor: String?,
        size: Int = 2,
        from: LocalDate = REPORT_DAY,
    ): AccountLedgerPage =
        reports.accountLedger(
            AccountLedgerQuery(
                organisationId = tenant.organisationId,
                actorId = actor,
                accountId = account,
                fromDate = from,
                toDate = REPORT_DAY,
                cursor = cursor,
                pageSize = size,
            ),
        )

    private fun ownOracle(
        tenant: JournalSchemaFixture.Tenant,
        account: UUID,
        asOf: LocalDate,
    ): BigDecimal =
        dsl
            .select(
                DSL.sum(
                    DSL
                        .`when`(JOURNAL_LINE.DIRECTION.eq("DEBIT"), JOURNAL_LINE.AMOUNT)
                        .otherwise(JOURNAL_LINE.AMOUNT.neg()),
                ),
            ).from(JOURNAL_LINE)
            .where(JOURNAL_LINE.ORGANISATION_ID.eq(tenant.organisationId))
            .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(account))
            .and(JOURNAL_LINE.POSTING_DATE.le(asOf))
            .fetchOne(0, BigDecimal::class.java)!!

    private fun functionalOracle(
        tenant: JournalSchemaFixture.Tenant,
        account: UUID,
        asOf: LocalDate,
    ): BigDecimal =
        dsl
            .select(DSL.sum(JOURNAL_LINE.SIGNED_FUNCTIONAL_AMOUNT))
            .from(JOURNAL_LINE)
            .where(JOURNAL_LINE.ORGANISATION_ID.eq(tenant.organisationId))
            .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(account))
            .and(JOURNAL_LINE.POSTING_DATE.le(asOf))
            .fetchOne(0, BigDecimal::class.java)!!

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
