package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.reconciliation.LedgerBalanceQuery
import com.finaxis.platform.accounting.application.reporting.AccountLedgerPage
import com.finaxis.platform.accounting.application.reporting.AccountLedgerQuery
import com.finaxis.platform.accounting.application.reporting.LedgerReportingService
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.ReportReaderFixture
import com.finaxis.platform.common.application.InvalidOperationException
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Walking a general-ledger account page by page is correct under concurrent writes, and its running
 * balance is one the server sealed rather than one the client supplied (BAL-04).
 *
 * `(posting_date, id)` ascending sorts a line backdated onto a day an earlier page already served
 * *before* the cursor, so no later page can reach it. Without protection the walk ends short by
 * that line and its closing balance disagrees with a fresh as-of read, and nothing says so; the
 * sub-ledger statement contract has had the protection since #142 and this read model had not.
 *
 * The cases that must not be refused matter as much as the one that must: a line recorded after the
 * cursor is forward progress, and one dated before the window is outside what the walk reads.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class LedgerAccountPagingIntegrationTests(
    private val dsl: DSLContext,
    private val reports: LedgerReportingService,
    private val balances: LedgerBalanceQuery,
    private val transactionManager: PlatformTransactionManager,
) {
    private val fixture = JournalSchemaFixture(dsl)
    private val readers = ReportReaderFixture(dsl)

    @Test
    fun `a walk resumes from sealed balances and its last page closes at the as-of balance`() {
        val tenant = fixture.createTenant("paging-walk")
        val actor = readers.reader(tenant.organisationId, "walk")
        post(tenant, OPENING_DAY, "100")
        LEDGER_LINES.forEach { post(tenant, REPORT_DAY, it) }

        val seen = mutableListOf<UUID>()
        var page = page(tenant, actor, OPENING_DAY, REPORT_DAY)
        var closing = page.openingSigned
        var pages = 0
        while (true) {
            assertEquals(
                0,
                closing.compareTo(page.openingSigned),
                "each page opens where the previous one closed, from a balance it was never given",
            )
            seen += page.movements.map { it.lineId }
            closing = page.closingSigned
            pages++
            val next = page.nextCursor ?: break
            page = page(tenant, actor, OPENING_DAY, REPORT_DAY, next)
        }

        assertEquals(seen.size, seen.distinct().size, "the keyset never repeats a line")
        assertEquals(LEDGER_LINES.size + 1, seen.size, "and never drops one")
        assertEquals(pages, (seen.size + 1) / 2, "two lines to a page")
        assertEquals(
            0,
            balances
                .signedBalanceAsOf(tenant.organisationId, tenant.debitAccountId, null, REPORT_DAY)
                .compareTo(closing),
            "the walk's closing balance is the account's balance at the end of the window",
        )
    }

    @Test
    fun `a line recorded behind the cursor refuses the next page instead of leaving it short`() {
        val tenant = fixture.createTenant("paging-stale")
        val actor = readers.reader(tenant.organisationId, "stale")
        post(tenant, OPENING_DAY, "100")
        LEDGER_LINES.forEach { post(tenant, REPORT_DAY, it) }
        val first = page(tenant, actor, OPENING_DAY, REPORT_DAY)
        val cursor = assertNotNull(first.nextCursor)

        // Dated on a day the walk has already served, recorded after it began: it sorts before the
        // cursor, so no later page could ever return it.
        post(tenant, OPENING_DAY, "7", business = REPORT_DAY)

        val failure =
            assertThrowsStale { page(tenant, actor, OPENING_DAY, REPORT_DAY, cursor) }
        assertEquals(PostingErrorCodes.REPORT_CURSOR_STALE, failure.code)
    }

    @Test
    fun `a line recorded after the cursor is forward progress, served by the page reaching it`() {
        val tenant = fixture.createTenant("paging-forward")
        val actor = readers.reader(tenant.organisationId, "forward")
        post(tenant, OPENING_DAY, "100")
        LEDGER_LINES.forEach { post(tenant, REPORT_DAY, it) }
        val first = page(tenant, actor, OPENING_DAY, REPORT_DAY)

        // Same day as the cursor and recorded later, so its id is larger and the next page's
        // keyset reaches it on its own: an ordinary posting, not a defect.
        post(tenant, REPORT_DAY, "1000")

        var page = page(tenant, actor, OPENING_DAY, REPORT_DAY, first.nextCursor)
        val served = page.movements.map { it.debit }.toMutableList()
        while (page.nextCursor != null) {
            page = page(tenant, actor, OPENING_DAY, REPORT_DAY, page.nextCursor)
            served += page.movements.map { it.debit }
        }

        assertTrue(
            served.any { it.compareTo(BigDecimal("1000")) == 0 },
            "the late same-day line is served by a later page",
        )
        assertEquals(
            0,
            balances
                .signedBalanceAsOf(tenant.organisationId, tenant.debitAccountId, null, REPORT_DAY)
                .compareTo(page.closingSigned),
            "and the walk still closes at the as-of balance",
        )
    }

    @Test
    fun `a line dated before the window is outside the walk and does not refuse it`() {
        val tenant = fixture.createTenant("paging-before-window")
        val actor = readers.reader(tenant.organisationId, "before")
        post(tenant, OPENING_DAY, "100")
        LEDGER_LINES.forEach { post(tenant, REPORT_DAY, it) }
        val first = page(tenant, actor, REPORT_DAY, REPORT_DAY)

        // Behind the cursor but before the window opened: the walk's running balance was sealed
        // from its own opening and stays consistent with that page, as a fresh walk begun then
        // would be.
        post(tenant, OPENING_DAY, "7", business = REPORT_DAY)

        val second = page(tenant, actor, REPORT_DAY, REPORT_DAY, first.nextCursor)

        assertEquals(0, first.closingSigned.compareTo(second.openingSigned))
    }

    @Test
    fun `a line committed after the walk began by a transaction open before it is caught`() {
        val tenant = fixture.createTenant("paging-in-flight")
        val actor = readers.reader(tenant.organisationId, "inflight")
        post(tenant, OPENING_DAY, "100")
        LEDGER_LINES.forEach { post(tenant, REPORT_DAY, it) }
        val started = CountDownLatch(1)
        val walked = CountDownLatch(1)
        lateinit var cursor: String

        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            val writer =
                executor.submit {
                    TransactionTemplate(transactionManager).execute {
                        // Gets its transaction id now, before the walk's snapshot exists, and
                        // commits only after: the case an id-ordered watermark cannot see.
                        dsl.fetchValue(DSL.field("txid_current()", Long::class.java))
                        started.countDown()
                        assertTrue(walked.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                        // The whole straggler journal in this transaction, as V46 requires,
                        // and under its top-level id, not a savepoint's later one; only its
                        // debit line is on the account the walk reads.
                        fixture.inCallerTransactionOrNew { journal ->
                            val header =
                                journal.insertJournalEntry(
                                    tenant,
                                    businessDate = REPORT_DAY,
                                    postingDate = OPENING_DAY,
                                    totalDebit = BigDecimal("7"),
                                    totalCredit = BigDecimal("7"),
                                )
                            journal.insertJournalLine(
                                tenant,
                                header,
                                lineNumber = 1,
                                amount = BigDecimal("7"),
                                postingDate = OPENING_DAY,
                            )
                            journal.insertJournalLine(
                                tenant,
                                header,
                                lineNumber = 2,
                                glAccountId = tenant.creditAccountId,
                                direction = "CREDIT",
                                amount = BigDecimal("7"),
                                postingDate = OPENING_DAY,
                            )
                        }
                        assertEquals(
                            2,
                            fixture.linesWrittenByTopLevelTransaction(tenant.organisationId),
                        )
                    }
                }
            assertTrue(started.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            cursor = assertNotNull(page(tenant, actor, OPENING_DAY, REPORT_DAY).nextCursor)
            walked.countDown()
            writer.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        }

        assertThrowsStale { page(tenant, actor, OPENING_DAY, REPORT_DAY, cursor) }
    }

    // ---- a late line recorded mid-walk (fix round 1) ------------------------------------------

    @Test
    fun `a line recorded mid-walk and served on a middle page does not refuse the pages after`() {
        val tenant = fixture.createTenant("paging-mid-walk")
        val actor = readers.reader(tenant.organisationId, "midwalk")
        spreadLedger(tenant)
        val first = page(tenant, actor, DAY_0, DAY_5)

        // Recorded after page 1 and dated after its cursor: forward progress, so page 2 serves it.
        // The pages that follow it must not mistake the line they just served for one they missed.
        post(tenant, DAY_2, "7")
        val pages = walkOn(tenant, actor, first)

        val served = pages.flatMap { page -> page.movements.map { it.debit } }
        assertEquals(1, served.count { it.compareTo(BigDecimal("7")) == 0 }, "served exactly once")
        val lateAt =
            pages.indexOfFirst { page ->
                page.movements.any {
                    it.debit.signum() > 0 &&
                        it.debit.compareTo(BigDecimal("7")) == 0
                }
            }
        assertTrue(lateAt in 1 until pages.lastIndex, "served on a middle page, pages follow it")
        assertEquals(0, asOf(tenant, DAY_5).compareTo(pages.last().closingSigned))
    }

    @Test
    fun `a line recorded behind the second page's cursor refuses the page after it`() {
        val tenant = fixture.createTenant("paging-stale-later")
        val actor = readers.reader(tenant.organisationId, "stalelater")
        spreadLedger(tenant)
        val second = page(tenant, actor, DAY_0, DAY_5, page(tenant, actor, DAY_0, DAY_5).nextCursor)
        val cursor = assertNotNull(second.nextCursor)

        // Behind page two's cursor, recorded after page two was read: the page that follows would
        // leave the walk short by it. This holds whichever page's snapshot the cursor carries,
        // since the line committed after both reads; which snapshot a cursor carries is proved by
        // the mid-walk test above, where the line is committed between the two reads.
        post(tenant, DAY_1, "7")

        assertThrowsStale { page(tenant, actor, DAY_0, DAY_5, cursor) }
    }

    @Test
    fun `a line committed while a page is read is refused on the next page, never skipped`() {
        val tenant = fixture.createTenant("paging-silent-miss")
        val actor = readers.reader(tenant.organisationId, "silent")
        spreadLedger(tenant)

        // Dated behind page two's cursor, so the next page could never return it. Page two is read
        // in a snapshot that predates it, and the token it seals must be that same snapshot: a
        // token minted after the line committed would count the line as already seen, the next page
        // would not refuse, and the walk would end short with nothing to say so.
        val second = pageReadWhileAnotherConnectionCommits(tenant, actor, DAY_0)

        assertThrowsStale { page(tenant, actor, DAY_0, DAY_5, second.nextCursor) }
    }

    @Test
    fun `a line committed while a page is read, dated after its cursor, is served by the next`() {
        val tenant = fixture.createTenant("paging-late-ahead")
        val actor = readers.reader(tenant.organisationId, "ahead")
        spreadLedger(tenant)

        val second = pageReadWhileAnotherConnectionCommits(tenant, actor, DAY_4)
        val pages = walkOn(tenant, actor, second)

        assertEquals(
            1,
            pages.sumOf { page ->
                page.movements.count { it.debit.compareTo(BigDecimal("7")) == 0 }
            },
        )
        assertEquals(0, asOf(tenant, DAY_5).compareTo(pages.last().closingSigned))
    }

    @Test
    fun `a cursor is refused for another actor, another window and another account`() {
        val tenant = fixture.createTenant("paging-binding")
        val actor = readers.reader(tenant.organisationId, "owner")
        val other = readers.reader(tenant.organisationId, "other")
        post(tenant, OPENING_DAY, "100")
        LEDGER_LINES.forEach { post(tenant, REPORT_DAY, it) }
        val cursor = assertNotNull(page(tenant, actor, OPENING_DAY, REPORT_DAY).nextCursor)

        assertRefusedAsInvalid("another actor") {
            page(tenant, other, OPENING_DAY, REPORT_DAY, cursor)
        }
        assertRefusedAsInvalid("another window") {
            page(tenant, actor, OPENING_DAY, REPORT_DAY.plusDays(1), cursor)
        }
        assertRefusedAsInvalid("another account") {
            reports.accountLedger(
                AccountLedgerQuery(
                    organisationId = tenant.organisationId,
                    actorId = actor,
                    accountId = tenant.creditAccountId,
                    fromDate = OPENING_DAY,
                    toDate = REPORT_DAY,
                    cursor = cursor,
                    pageSize = 2,
                ),
            )
        }
    }

    @Test
    fun `the last page carries no cursor`() {
        val tenant = fixture.createTenant("paging-last")
        val actor = readers.reader(tenant.organisationId, "last")
        post(tenant, REPORT_DAY, "10")

        assertNull(page(tenant, actor, REPORT_DAY, REPORT_DAY).nextCursor)
    }

    private fun page(
        tenant: JournalSchemaFixture.Tenant,
        actor: UUID,
        from: LocalDate,
        to: LocalDate,
        cursor: String? = null,
    ): AccountLedgerPage =
        reports.accountLedger(
            AccountLedgerQuery(
                organisationId = tenant.organisationId,
                actorId = actor,
                accountId = tenant.debitAccountId,
                fromDate = from,
                toDate = to,
                cursor = cursor,
                pageSize = 2,
            ),
        )

    /** 100 on day 0, then pairs on days 1, 3 and 5: with two lines to a page, four pages. */
    private fun spreadLedger(tenant: JournalSchemaFixture.Tenant) {
        post(tenant, DAY_0, "100")
        listOf(
            DAY_1 to "10",
            DAY_1 to "20",
            DAY_3 to "30",
            DAY_3 to "40",
            DAY_5 to "50",
            DAY_5 to "60",
        ).forEach { (day, amount) -> post(tenant, day, amount) }
    }

    private fun walkOn(
        tenant: JournalSchemaFixture.Tenant,
        actor: UUID,
        first: AccountLedgerPage,
    ): List<AccountLedgerPage> {
        val pages = mutableListOf(first)
        while (true) {
            val cursor = pages.last().nextCursor ?: break
            pages += page(tenant, actor, DAY_0, DAY_5, cursor)
        }
        return pages
    }

    private fun asOf(
        tenant: JournalSchemaFixture.Tenant,
        day: LocalDate,
    ): BigDecimal =
        balances.signedBalanceAsOf(tenant.organisationId, tenant.debitAccountId, null, day)

    /**
     * Page two of the spread ledger, read inside a `REPEATABLE_READ` transaction whose snapshot is
     * fixed before another connection commits a line of 7 on [lateDay]: the page therefore neither
     * sees the line nor is refused for it, and the cursor it seals is the one under test.
     */
    private fun pageReadWhileAnotherConnectionCommits(
        tenant: JournalSchemaFixture.Tenant,
        actor: UUID,
        lateDay: LocalDate,
    ): AccountLedgerPage {
        val cursor = assertNotNull(page(tenant, actor, DAY_0, DAY_5).nextCursor)
        val template =
            TransactionTemplate(transactionManager).apply {
                isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
            }
        return Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            checkNotNull(
                template.execute {
                    // Any statement fixes a REPEATABLE_READ transaction's snapshot.
                    dsl.fetchValue(
                        "SELECT count(*) FROM journal_line WHERE organisation_id = ?",
                        tenant.organisationId,
                    )
                    executor
                        .submit {
                            post(
                                tenant,
                                lateDay,
                                "7",
                            )
                        }.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    page(tenant, actor, DAY_0, DAY_5, cursor)
                },
            )
        }
    }

    private fun assertThrowsStale(call: () -> Unit): InvalidOperationException {
        val failure = runCatching(call).exceptionOrNull()
        assertTrue(
            failure is InvalidOperationException &&
                failure.code == PostingErrorCodes.REPORT_CURSOR_STALE,
            "expected the page to be refused as stale, got ${failure ?: "a page"}",
        )
        return failure
    }

    private fun assertRefusedAsInvalid(
        what: String,
        call: () -> Unit,
    ) {
        val failure = runCatching(call).exceptionOrNull()
        assertTrue(
            failure is InvalidOperationException &&
                failure.code == PostingErrorCodes.REPORT_CURSOR_INVALID,
            "expected a cursor offered for $what to be refused, got ${failure ?: "a page"}",
        )
    }

    private fun post(
        tenant: JournalSchemaFixture.Tenant,
        postingDate: LocalDate,
        amount: String,
        business: LocalDate = postingDate,
    ) {
        val money = BigDecimal(amount)
        fixture.inTransaction { journal ->
            val entryId =
                journal.insertJournalEntry(
                    tenant,
                    totalDebit = money,
                    totalCredit = money,
                    businessDate = business,
                    postingDate = postingDate,
                )
            journal.insertJournalLine(
                tenant,
                entryId,
                lineNumber = 1,
                glAccountId = tenant.debitAccountId,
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
        val LEDGER_LINES = listOf("10", "20", "30", "40")
        val DAY_0: LocalDate = OPENING_DAY
        val DAY_1: LocalDate = OPENING_DAY.plusDays(1)
        val DAY_2: LocalDate = OPENING_DAY.plusDays(2)
        val DAY_3: LocalDate = OPENING_DAY.plusDays(3)
        val DAY_4: LocalDate = OPENING_DAY.plusDays(4)
        val DAY_5: LocalDate = OPENING_DAY.plusDays(5)
        const val TIMEOUT_SECONDS = 10L
    }
}
