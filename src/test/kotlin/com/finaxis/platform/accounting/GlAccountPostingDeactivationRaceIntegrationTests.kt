package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.GlAccountLifecycleService
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.GlAccountTransitionCommand
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.LockOverlapProbe
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A real posting racing the deactivation of the account it posts to (#395), in both orders, each
 * forced with latches and observed in PostgreSQL's lock catalogue rather than hoped for.
 *
 * The lock-level suite (`GlAccountPostingLockConcurrencyIntegrationTests` L2 and L3) proves that
 * the posting's shared account lock and the deactivation's exclusive one exclude each other; it
 * takes the locks directly and posts nothing, so it cannot say what either side *decides* once it
 * gets in. These scenarios drive the real engine and the real lifecycle service:
 *
 * - **a posting in flight**: the deactivation waits for it and then reads the balance the posting
 *   left, so it is refused with `GL_ACCOUNT_HAS_OPEN_POSITION`. The guard pinned is that
 *   [GlAccountLifecycleService.deactivate] reads its preconditions *under* the account's lock: read
 *   before it, the balance is zero, the deactivation then waits for the lock and withdraws an
 *   account that carries a balance;
 * - **a deactivation in flight**: the posting waits for it and then finds the account withdrawn,
 *   so it is refused with `ACCOUNT_NOT_POSTABLE` and writes no line. What is pinned is the
 *   outcome: the engine's eligibility check judges the *committed* status. Two mechanisms each
 *   hold it on their own, the engine's shared account lock (`lockForPosting`) and the posting
 *   transaction's `SERIALIZABLE` retry (with the line's foreign-key key-share wait), so removing
 *   only the shared lock leaves this test green; removing the eligibility check fails it.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class GlAccountPostingDeactivationRaceIntegrationTests(
    private val lifecycle: GlAccountLifecycleService,
    private val accounts: GlAccountStore,
    private val postings: PostingTransactionBoundary,
    private val dsl: DSLContext,
    engine: PostingEngine,
    transactionManager: PlatformTransactionManager,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val fx =
        JournalReversalFixture(dsl, engine, tenants, JournalSchemaFixture(dsl), postings)
    private val probe = LockOverlapProbe(dsl)
    private val transactions = TransactionTemplate(transactionManager)

    @Test
    fun `a deactivation that waits for a posting in flight is refused by the balance it left`() {
        val tenant = fx.provisionTenant("race-deactivate-vs-posting")
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holderPid = AtomicInteger()

        val (posting, deactivation) =
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val posting =
                    executor.submit {
                        fx.inContext(tenant, MAKER) {
                            postings.execute("A posting held open across a deactivation") {
                                fx
                                    .postExplicit(tenant, "race-post-${uuidV7()}", "75.00")
                                    .also {
                                        holderPid.set(probe.currentBackendPid())
                                        held.countDown()
                                        assertTrue(release.await(LATCH_SECONDS, TimeUnit.SECONDS))
                                    }
                            }
                        }
                    }
                assertTrue(held.await(LATCH_SECONDS, TimeUnit.SECONDS))

                val deactivation =
                    executor.submit { deactivate(tenant) }
                // The deactivation is parked behind the uncommitted posting, which is what makes
                // the balance it reads afterwards the posting's. Without the wait the scenario
                // would be the sequential one the positions suite already covers.
                probe.awaitBlockedBehind(holderPid.get())
                release.countDown()
                posting to deactivation
            }

        posting.get(FUTURE_SECONDS, TimeUnit.SECONDS)
        assertEquals(PostingErrorCodes.GL_ACCOUNT_HAS_OPEN_POSITION, failureOf(deactivation).code)
        assertEquals(GlAccountStatus.ACTIVE, statusOf(tenant))
    }

    @Test
    fun `a posting that waits for a deactivation in flight is refused and writes no line`() {
        val tenant = fx.provisionTenant("race-posting-vs-deactivate")
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holderPid = AtomicInteger()

        val (deactivation, posting) =
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val deactivation =
                    executor.submit {
                        transactions.executeWithoutResult {
                            deactivate(tenant)
                            holderPid.set(probe.currentBackendPid())
                            held.countDown()
                            assertTrue(release.await(LATCH_SECONDS, TimeUnit.SECONDS))
                        }
                    }
                assertTrue(held.await(LATCH_SECONDS, TimeUnit.SECONDS))

                val posting =
                    executor.submit {
                        fx.postOriginal(tenant, reference = "race-${uuidV7()}")
                    }
                probe.awaitBlockedBehind(holderPid.get())
                release.countDown()
                deactivation to posting
            }

        deactivation.get(FUTURE_SECONDS, TimeUnit.SECONDS)
        assertEquals(PostingErrorCodes.ACCOUNT_NOT_POSTABLE, failureOf(posting).code)
        assertEquals(GlAccountStatus.INACTIVE, statusOf(tenant))
        assertEquals(
            0,
            dsl.fetchCount(
                JOURNAL_LINE,
                JOURNAL_LINE.ORGANISATION_ID
                    .eq(tenant.organisationId)
                    .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(tenant.debitAccountId)),
            ),
            "no line may land on an account that was withdrawn first",
        )
    }

    // ---- helpers ------------------------------------------------------------------------------

    private fun deactivate(tenant: JournalReversalFixture.Tenant) =
        fx.inContext(tenant, MAKER) {
            lifecycle.deactivate(
                GlAccountTransitionCommand(
                    tenant.organisationId,
                    tenant.debitAccountId,
                    MAKER,
                    "Retired",
                ),
            )
        }

    private fun statusOf(tenant: JournalReversalFixture.Tenant) =
        accounts.findById(tenant.organisationId, tenant.debitAccountId)?.status

    /** The application error a task failed with, unwrapped from the future's own wrapper. */
    private fun failureOf(task: Future<*>): ApplicationException {
        val thrown = runCatching { task.get(FUTURE_SECONDS, TimeUnit.SECONDS) }.exceptionOrNull()
        val cause = (thrown as? ExecutionException)?.cause
        return cause as? ApplicationException
            ?: throw AssertionError("expected the task to be refused by the application: $thrown")
    }

    private companion object {
        val MAKER: UUID = JournalReversalFixture.MAKER

        const val LATCH_SECONDS = 20L
        const val FUTURE_SECONDS = 60L
    }
}
