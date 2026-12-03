package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.support.LockOverlapProbe
import com.finaxis.platform.accounting.support.PostingTenantFixture
import com.finaxis.platform.accounting.support.PostingTenantFixture.Tenant
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.ConcurrencyFailureException
import org.springframework.test.context.TestConstructor
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Branch postability against a posting whose snapshot predates a branch suspension (#357).
 *
 * The fifth real-time gate of ADR 0026. Until #357 the branch was read with a plain `SELECT`, so at
 * `SERIALIZABLE` a suspension committed after the posting pinned its snapshot was invisible and a
 * journal committed into a branch that was no longer postable - one rw-dependency edge, no cycle,
 * nothing for SSI to abort. The repair is the shape the period, the currency and the business date
 * already use: a **locking** read of the branch row, taken in `postNew`, after the claim, so a
 * replay still locks nothing.
 *
 * Both orders are proved, as for the business date: a suspension that commits first aborts or
 * refuses the posting, and a suspension that starts second waits for the posting in flight.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class BranchPostabilityRaceIntegrationTests(
    private val postingTransactions: PostingTransactionBoundary,
    private val dsl: DSLContext,
    engine: PostingEngine,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val posting =
        PostingTenantFixture(dsl, organisationProvisioningService, engine, ACTOR)

    private val probe = LockOverlapProbe(dsl)

    /**
     * The regression. The posting's snapshot is pinned by a read of the `organisation` row - what
     * the product's own first statement does in production - and only then, from a second
     * connection at `READ COMMITTED`, is the branch suspended and committed. Without the locking
     * read the posting resumes, reads `ACTIVE` from its snapshot and commits a journal.
     */
    @Test
    fun `a branch suspended after the snapshot cannot receive a journal`() {
        val tenant = posting.provisionTenant("engine-branch-window")
        val suspended = AtomicBoolean()

        val outcome =
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                runCatching {
                    posting.inContext(tenant) {
                        postingTransactions.execute("A posting racing a branch suspension") {
                            pinSnapshot(tenant)
                            if (suspended.compareAndSet(false, true)) {
                                executor
                                    .submit<Unit> { suspendBranch(tenant) }
                                    .get(FUTURE_TIMEOUT, TimeUnit.SECONDS)
                            }
                            posting.post(tenant, reference = "dep-branch-window")
                        }
                    }
                }
            }

        assertEquals(SUSPENDED, branchStatus(tenant), "the suspension must have committed")
        assertEquals(
            0,
            committedJournals(tenant),
            "a journal committed into a branch suspended before it committed: branch postability " +
                "was decided from the posting's pinned snapshot",
        )
        val failure = assertNotNull(outcome.exceptionOrNull(), "the posting was not refused")
        assertTrue(
            isAbortedOrRefused(failure),
            "the posting failed, but not as a serialization failure or a branch refusal: " +
                "${failure::class.qualifiedName}: ${failure.message}",
        )
    }

    /**
     * The other acquisition order: a posting holding the branch `FOR SHARE` makes a suspension
     * wait, proved out of PostgreSQL's lock catalogues rather than from thread timing.
     */
    @Test
    fun `a branch suspension waits for the postings already in flight`() {
        val tenant = posting.provisionTenant("engine-branch-wait")
        val postingApplied = CountDownLatch(1)
        val releasePosting = CountDownLatch(1)
        val holder = AtomicInteger()
        val suspensionReturned = AtomicBoolean()

        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            val first =
                executor.submit {
                    posting.inContext(tenant) {
                        postingTransactions.execute("A posting the suspension must wait for") {
                            holder.set(probe.currentBackendPid())
                            posting.post(tenant, reference = "dep-branch-wait")
                            postingApplied.countDown()
                            assertTrue(releasePosting.await(LATCH_TIMEOUT, TimeUnit.SECONDS))
                        }
                    }
                }
            assertTrue(postingApplied.await(LATCH_TIMEOUT, TimeUnit.SECONDS))

            val suspension =
                executor.submit { suspendBranch(tenant).also { suspensionReturned.set(true) } }

            probe.awaitBlockedOnRelationBehind(holder.get(), "branch")
            assertFalse(
                suspensionReturned.get(),
                "the suspension committed while the posting was still uncommitted, so a branch " +
                    "can still be suspended under a posting already in flight",
            )

            releasePosting.countDown()
            first.get(FUTURE_TIMEOUT, TimeUnit.SECONDS)
            suspension.get(FUTURE_TIMEOUT, TimeUnit.SECONDS)
        }

        assertEquals(SUSPENDED, branchStatus(tenant))
        assertEquals(1, committedJournals(tenant), "the posting that held the lock must commit")
    }

    private fun pinSnapshot(tenant: Tenant) {
        dsl
            .select(ORGANISATION.BASE_CURRENCY_CODE)
            .from(ORGANISATION)
            .where(ORGANISATION.ID.eq(tenant.organisationId))
            .fetchOne()
    }

    /** Commits `ACTIVE -> SUSPENDED` from another connection, at the default isolation level. */
    private fun suspendBranch(tenant: Tenant) {
        val updated =
            dsl
                .update(BRANCH)
                .set(BRANCH.STATUS, SUSPENDED)
                .set(BRANCH.ROW_VERSION, BRANCH.ROW_VERSION.plus(1))
                .where(BRANCH.ORGANISATION_ID.eq(tenant.organisationId))
                .and(BRANCH.ID.eq(tenant.branchId))
                .execute()
        assertEquals(1, updated, "the suspension must have hit exactly one branch row")
    }

    private fun branchStatus(tenant: Tenant): String? =
        dsl
            .select(BRANCH.STATUS)
            .from(BRANCH)
            .where(BRANCH.ID.eq(tenant.branchId))
            .fetchOne(BRANCH.STATUS)

    private fun committedJournals(tenant: Tenant): Int =
        dsl.fetchCount(JOURNAL_ENTRY, JOURNAL_ENTRY.ORGANISATION_ID.eq(tenant.organisationId))

    /** A serialization failure, an exhausted retry, or the retry's own branch refusal. */
    private fun isAbortedOrRefused(failure: Throwable): Boolean =
        failure is ConcurrencyFailureException ||
            (
                failure is ConflictException &&
                    failure.code in
                    setOf(
                        PostingErrorCodes.BRANCH_NOT_POSTABLE,
                        PostingErrorCodes.POSTING_RETRIES_EXHAUSTED,
                    )
            ) ||
            generateSequence(failure) { it.cause.takeIf { cause -> cause !== it } }
                .any { it is SQLException && it.sqlState == SERIALIZATION_FAILURE }

    private companion object {
        /** The `V3` bootstrap administrator; `audit_event.actor_user_id` is a real foreign key. */
        val ACTOR: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
        const val LATCH_TIMEOUT = 10L
        const val FUTURE_TIMEOUT = 60L
        const val SUSPENDED = "SUSPENDED"
        const val SERIALIZATION_FAILURE = "40001"
    }
}
