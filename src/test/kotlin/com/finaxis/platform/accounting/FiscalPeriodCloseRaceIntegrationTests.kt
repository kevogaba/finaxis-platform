package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.FiscalCalendarQueryService
import com.finaxis.platform.accounting.application.FiscalPeriodLifecycleService
import com.finaxis.platform.accounting.application.FiscalPeriodStateChangeCommand
import com.finaxis.platform.accounting.application.FiscalPeriodStateStore
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.accounting.support.LockOverlapProbe
import com.finaxis.platform.accounting.support.PostingTenantFixture
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.FISCAL_PERIOD_TRANSITION_LOG
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The close guards decide under the period's lock, proved with real interleavings (#363, COA-02).
 *
 * Both scenarios hold one transaction open and uncommitted, start the close in another, wait until
 * PostgreSQL reports a backend genuinely blocked behind the holder, and only then release it, so
 * the close's answer rests on what the lock made it wait for and not on thread timing. A guard that
 * read its input before taking the lock would not block at all, and the probe would time out: the
 * scenarios fail without the lock rather than passing on scheduling.
 *
 * - **A refusal under the lock.** A reopen of the previous period is in flight when the close
 *   starts. The close is refused with `previous_not_closed`, because it waited for the reopen to
 *   commit and then read the previous period as open - not as the closed period it was when the
 *   close began.
 * - **A proof under the lock.** A posting into the period is in flight when the close starts. The
 *   close waits for it, and the totals it records include that posting: they are what the close
 *   froze, not what was committed when it was asked.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class FiscalPeriodCloseRaceIntegrationTests(
    private val lifecycle: FiscalPeriodLifecycleService,
    private val queries: FiscalCalendarQueryService,
    private val periods: FiscalPeriodStateStore,
    engine: PostingEngine,
    private val postingTransactions: PostingTransactionBoundary,
    transactionManager: PlatformTransactionManager,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val posting = PostingTenantFixture(dsl, organisationProvisioningService, engine, ADMIN)
    private val transactions = TransactionTemplate(transactionManager)
    private val probe = LockOverlapProbe(dsl)

    @Test
    fun `a close refused because the previous period was reopened while it waited`() {
        val tenant = posting.provisionTenant("close-race-previous")
        val earlier = FiscalPeriodKey(tenant.organisationId, tenant.periodId)
        setStatus(earlier, FiscalPeriodStatus.CLOSED)
        val later = laterPeriod(tenant)
        moveBusinessDate(tenant, periodEndOf(later).plusDays(1))
        val reopenLocked = CountDownLatch(1)
        val releaseReopen = CountDownLatch(1)
        val holderPid = AtomicInteger()

        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            val reopen =
                executor.submit {
                    transactions.execute {
                        // What reopen does: the exclusive lock, then the new status, uncommitted.
                        periods.lockForStateChange(earlier)
                        periods.updateStatus(earlier, FiscalPeriodStatus.OPEN, ADMIN, "Late")
                        holderPid.set(probe.currentBackendPid())
                        reopenLocked.countDown()
                        assertTrue(releaseReopen.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    }
                }
            assertTrue(reopenLocked.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))

            val close =
                executor.submit<String> {
                    runCatching {
                        withRequestContext {
                            lifecycle.close(
                                FiscalPeriodStateChangeCommand(later, ADMIN, "Month end"),
                            )
                        }
                    }.fold({ "closed" }, { (it as? ApplicationException)?.code ?: it.toString() })
                }
            // The barrier that gives the scenario its teeth: with the predecessor read taken
            // without a lock the close never blocks and this times out instead of passing.
            probe.awaitBlockedBehind(holderPid.get())
            assertTrue(!close.isDone, "the close decided before the reopen committed")
            releaseReopen.countDown()
            reopen.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)

            assertEquals(
                "accounting.fiscal_period_previous_not_closed",
                close.get(TIMEOUT_SECONDS, TimeUnit.SECONDS),
            )
        }

        assertEquals(FiscalPeriodStatus.OPEN, statusOf(later))
        assertTrue(transitionsOf(later).isEmpty(), "a refused close leaves no log row")
    }

    @Test
    fun `a close waits for a posting in flight and its proof includes that posting`() {
        val tenant = posting.provisionTenant("close-race-proof")
        posting.endYearAfterPeriod(tenant.organisationId)
        val key = FiscalPeriodKey(tenant.organisationId, tenant.periodId)
        val periodEnd = periodEndOf(key)
        // The business date moves past the period first, so the close is allowed to run; a
        // posting then reaches the period by back-dating, which takes no lock on the business
        // date row (a current-dated one would hold it, and this move would queue behind it).
        moveBusinessDate(tenant, periodEnd.plusDays(1))
        val posted = CountDownLatch(1)
        val releasePosting = CountDownLatch(1)
        val holderPid = AtomicInteger()

        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            val postingTask =
                executor.submit {
                    postingTransactions.execute("a posting in flight") {
                        posting.inContext(tenant) {
                            posting.post(
                                tenant,
                                reference = "race-1",
                                debit = AMOUNT,
                                dates = PostingDateRequest(postingDate = periodEnd),
                            )
                        }
                        holderPid.set(probe.currentBackendPid())
                        posted.countDown()
                        assertTrue(releasePosting.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    }
                }
            assertTrue(posted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))

            val close =
                executor.submit {
                    withRequestContext {
                        lifecycle.close(FiscalPeriodStateChangeCommand(key, ADMIN, "Month end"))
                    }
                }
            probe.awaitBlockedBehind(holderPid.get())
            assertTrue(!close.isDone, "the close did not wait for the posting in flight")
            releasePosting.countDown()
            postingTask.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)

            close.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        }

        assertEquals(FiscalPeriodStatus.CLOSED, statusOf(key))
        val evidence = requireNotNull(withRequestContext { queries.closeEvidence(key, ADMIN) })
        assertEquals(0, BigDecimal(AMOUNT).compareTo(evidence.debitTotal))
        assertEquals(0, BigDecimal(AMOUNT).compareTo(evidence.creditTotal))
        assertEquals(2, evidence.accountsMoved)
        assertEquals(periodEnd, evidence.periodEnd)
    }

    /** The calendar month after the tenant's own period, in the same year row, `OPEN`. */
    private fun laterPeriod(tenant: PostingTenantFixture.Tenant): FiscalPeriodKey {
        val start = periodEndOf(FiscalPeriodKey(tenant.organisationId, tenant.periodId)).plusDays(1)
        val now = OffsetDateTime.now()
        val yearId =
            requireNotNull(
                dsl
                    .select(ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID)
                    .from(ACCOUNTING_FISCAL_PERIOD)
                    .where(ACCOUNTING_FISCAL_PERIOD.ID.eq(tenant.periodId))
                    .fetchOne(ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID),
            )
        val id =
            dsl
                .insertInto(ACCOUNTING_FISCAL_PERIOD)
                .set(ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID, tenant.organisationId)
                .set(ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID, yearId)
                .set(ACCOUNTING_FISCAL_PERIOD.PERIOD_NUMBER, LATER_NUMBER)
                .set(ACCOUNTING_FISCAL_PERIOD.PERIOD_NAME, "The month after")
                .set(ACCOUNTING_FISCAL_PERIOD.START_DATE, start)
                .set(ACCOUNTING_FISCAL_PERIOD.END_DATE, start.withDayOfMonth(start.lengthOfMonth()))
                .set(ACCOUNTING_FISCAL_PERIOD.STATUS, FiscalPeriodStatus.OPEN.name)
                .set(ACCOUNTING_FISCAL_PERIOD.CREATED_AT, now)
                .set(ACCOUNTING_FISCAL_PERIOD.UPDATED_AT, now)
                .returning(ACCOUNTING_FISCAL_PERIOD.ID)
                .fetchOne()!!
                .id!!
        return FiscalPeriodKey(tenant.organisationId, id)
    }

    private fun setStatus(
        key: FiscalPeriodKey,
        status: FiscalPeriodStatus,
    ) {
        dsl
            .update(ACCOUNTING_FISCAL_PERIOD)
            .set(ACCOUNTING_FISCAL_PERIOD.STATUS, status.name)
            .where(ACCOUNTING_FISCAL_PERIOD.ID.eq(key.fiscalPeriodId))
            .execute()
    }

    private fun moveBusinessDate(
        tenant: PostingTenantFixture.Tenant,
        date: LocalDate,
    ) {
        dsl
            .update(BUSINESS_DATE)
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, date)
            .set(BUSINESS_DATE.ROW_VERSION, BUSINESS_DATE.ROW_VERSION.plus(1))
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(tenant.organisationId))
            .execute()
    }

    private fun periodEndOf(key: FiscalPeriodKey): LocalDate =
        requireNotNull(periods.findById(key)).endDate

    private fun statusOf(key: FiscalPeriodKey) = requireNotNull(periods.findById(key)).status

    private fun transitionsOf(key: FiscalPeriodKey): List<String?> =
        dsl
            .select(FISCAL_PERIOD_TRANSITION_LOG.TRANSITION_NAME)
            .from(FISCAL_PERIOD_TRANSITION_LOG)
            .where(FISCAL_PERIOD_TRANSITION_LOG.ENTITY_ID.eq(key.fiscalPeriodId))
            .fetch(FISCAL_PERIOD_TRANSITION_LOG.TRANSITION_NAME)

    private companion object {
        /** The `V3` bootstrap administrator: `TENANT_ADMIN` holds every tenant-scope code. */
        val ADMIN: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
        const val AMOUNT = "250.00"
        const val TIMEOUT_SECONDS = 30L
        const val LATER_NUMBER = 99
    }
}
