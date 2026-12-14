package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ledger.JournalReadStore
import com.finaxis.platform.accounting.application.ledger.JournalReversalService
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.LockOverlapProbe
import com.finaxis.platform.accounting.support.PostingMeterReads
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.persistence.AdvisoryLockNamespace
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import io.micrometer.core.instrument.MeterRegistry
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.interceptor.TransactionAspectSupport
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A journal is reversed at most once, against PostgreSQL through the production wiring (#43,
 * PST-20): sequentially, by two overlapping reversers, and when the first claimant rolls back.
 *
 * Split out of [JournalReversalIntegrationTests], which keeps what a reversal writes;
 * [JournalReversalControlsIntegrationTests] holds the refusals.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class JournalReversalAtMostOnceIntegrationTests(
    private val postingService: PostingService,
    private val reversals: JournalReversalService,
    private val postings: PostingTransactionBoundary,
    private val journals: JournalReadStore,
    private val dsl: DSLContext,
    private val meterRegistry: MeterRegistry,
    transactionManager: PlatformTransactionManager,
    engine: PostingEngine,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    /** For the scenarios that only hold a lock or read; nothing that posts may use it. */
    private val transactions = TransactionTemplate(transactionManager)
    private val fx =
        JournalReversalFixture(
            dsl,
            engine,
            TenantAdminOrganisationFixture(organisationProvisioningService, dsl),
            JournalSchemaFixture(dsl),
            postings,
        )
    private val probe = LockOverlapProbe(dsl)

    /**
     * PST-20 (#398): a reversal retried after a lost response gets the reversal it made back, as
     * any posting's retry does, instead of `journal_already_reversed`; it was refused before. A
     * retry is the same reversal by the engine's fingerprint rule (ADR 0023), which never sees the
     * reason, so a reworded reason is still a retry. A reversal asserting other inputs (here an
     * explicit posting date where the first gave none) is a second reversal and is still refused
     * by name. Either way exactly one reversal exists and its audit row is the only one.
     */
    @Test
    fun `a journal is reversed at most once, sequentially, and its retry gets the receipt back`() {
        val tenant = fx.provisionTenant("reversal-once")
        val original = fx.postOriginal(tenant)
        val first =
            fx.inContext(tenant, tenant.checker) {
                postingService.reverse(
                    fx.command(tenant, original.journalEntryId, reason = "First"),
                )
            }

        val retry =
            fx.inContext(tenant, tenant.checker) {
                postingService.reverse(
                    fx.command(tenant, original.journalEntryId, reason = "Second"),
                )
            }
        assertEquals(first.copy(replayed = true), retry, "the retry is answered with the receipt")

        val second =
            assertFailsWith<ConflictException> {
                fx.inContext(tenant, tenant.checker) {
                    postingService.reverse(
                        fx.command(
                            tenant,
                            original.journalEntryId,
                            reason = "Second",
                            dates = PostingDateRequest(postingDate = tenant.businessDate),
                        ),
                    )
                }
            }
        assertEquals(PostingErrorCodes.JOURNAL_ALREADY_REVERSED, second.code)
        assertEquals(1, fx.reversalsOf(tenant, original.journalEntryId))
        assertEquals(
            1,
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID
                    .eq(tenant.organisationId)
                    .and(AUDIT_EVENT.ACTION.eq("journal.reverse")),
            ),
            "a replay writes no second audit row",
        )
    }

    /**
     * Two checkers race to reverse a fresh journal.
     *
     * Releasing them from one latch would prove only that they started together - the first could
     * commit before the second issued a statement, leaving the sequential path above as the only
     * thing actually exercised, and the scenario green with `PostgresJournalReversalLock` deleted.
     *
     * So the overlap is established first: a third transaction takes the reversal's own advisory
     * key and holds it, both racers are proved to be parked on that exact key at the same moment,
     * and only then is the key released. Both are then demonstrably inside their transactions
     * together. The advisory lock serialises them, exactly one reversal exists, and the loser is
     * refused - never with a unique violation, and never by writing a second reversal.
     *
     * **The loser is refused by name.** The postings run at `SERIALIZABLE`, and a racer that waited
     * on the advisory key fixed its snapshot before it began to wait, so its first attempt does not
     * see the reversal the winner committed; it proceeds until the tenant's gapless
     * `reference_sequence` row, which the winner has since updated, and PostgreSQL aborts it with
     * `40001`. `PostingService.reverse` goes through the retry boundary, and the retried attempt
     * opens on a fresh snapshot that contains the winner's reversal. The two reversals assert the
     * same inputs, so the retried attempt is a replay of the winner (PST-20, #398): both answers
     * carry the one receipt, one of them `replayed`. The raw serialization failure is unreachable
     * from this entry point (the boundary translates an exhausted budget into its own named
     * conflict), so a refusal of either racer is a regression, not a variant (PST-16).
     */
    @Test
    fun `an already-reversed journal records rejected reversal_refused, once`() {
        val tenant = fx.provisionTenant("reversal-again-meter")
        val original = fx.postOriginal(tenant)
        fx.inContext(tenant, tenant.checker) {
            postingService.reverse(fx.command(tenant, original.journalEntryId, reason = "First"))
        }
        val attempts = PostingMeterReads.attempts(meterRegistry, "reversal", "rejected")
        val refused = PostingMeterReads.rejections(meterRegistry, "reversal", "reversal_refused")
        val conflicts = PostingMeterReads.rejections(meterRegistry, "reversal", "request_conflict")

        val second =
            assertFailsWith<ConflictException> {
                fx.inContext(tenant, tenant.checker) {
                    postingService.reverse(
                        fx.command(
                            tenant,
                            original.journalEntryId,
                            reason = "Second",
                            dates = PostingDateRequest(postingDate = tenant.businessDate),
                        ),
                    )
                }
            }

        assertEquals(PostingErrorCodes.JOURNAL_ALREADY_REVERSED, second.code)
        assertEquals(
            attempts + 1,
            PostingMeterReads.attempts(meterRegistry, "reversal", "rejected"),
        )
        assertEquals(
            refused + 1,
            PostingMeterReads.rejections(meterRegistry, "reversal", "reversal_refused"),
        )
        assertEquals(
            conflicts,
            PostingMeterReads.rejections(meterRegistry, "reversal", "request_conflict"),
            "the engine's conflict is the same refusal, not a second one",
        )
    }

    @Test
    fun `a journal is reversed at most once by two overlapping reversers`() {
        val tenant = fx.provisionTenant("reversal-once-concurrent")
        val racedOriginal = fx.postOriginal(tenant, reference = "dep-race")
        val reversalKey = fx.reversalLockKey(tenant, racedOriginal.journalEntryId)
        val keyHeld = CountDownLatch(1)
        val releaseKey = CountDownLatch(1)
        val outcomes =
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val holder = executor.submit { holdReversalKey(reversalKey, keyHeld, releaseKey) }
                assertTrue(keyHeld.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                val racers =
                    (1..2).map { executor.submitReversal(tenant, racedOriginal.journalEntryId) }

                probe.awaitBlockedOnAdvisoryKey(
                    AdvisoryLockNamespace.ACCOUNTING_JOURNAL_REVERSAL,
                    reversalKey,
                    waiters = 2,
                )
                assertEquals(
                    0,
                    fx.reversalsOf(tenant, racedOriginal.journalEntryId),
                    "neither racer got past the advisory lock while it was held elsewhere",
                )

                releaseKey.countDown()
                holder.get(FUTURE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                racers.map { it.outcome() }
            }
        val receipts = outcomes.map { it.getOrThrow() }
        assertEquals(
            listOf(false, true),
            receipts.map { it.replayed }.sorted(),
            "one racer writes the reversal, the other replays it: $receipts",
        )
        assertEquals(1, receipts.map { it.copy(replayed = false) }.distinct().size, "$receipts")
        assertEquals(1, fx.reversalsOf(tenant, racedOriginal.journalEntryId))
    }

    /**
     * The other side of the advisory lock, and the one nothing covered: the first claimant rolls
     * back while a second reverser is parked on its key.
     *
     * `pg_advisory_xact_lock` is released by rollback exactly as by commit, so the waiter wakes,
     * finds no reversal, and becomes the one that writes it. A journal whose only reversal attempt
     * rolled back must stay reversible - otherwise a failed correction would strand it forever.
     *
     * The abandoned attempt rolls back without committing anything, so the waiter's own snapshot
     * is never stale against it and no `40001` enters this scenario: what the waiter contends for
     * is the advisory key alone.
     */
    @Test
    fun `a reversal that rolls back leaves the journal reversible and the waiter wins`() {
        val tenant = fx.provisionTenant("reversal-rollback")
        val original = fx.postOriginal(tenant, reference = "dep-rollback")
        val reversalKey = fx.reversalLockKey(tenant, original.journalEntryId)
        val reversalApplied = CountDownLatch(1)
        val releaseRollback = CountDownLatch(1)
        val waiterReturned = AtomicBoolean()

        val winner =
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val abandoned =
                    executor.submit {
                        fx.inContext(tenant, tenant.checker) {
                            // The abandoned attempt enters through the same boundary production
                            // enters through, and calls `JournalReversalService.reverse` - which is
                            // `Propagation.MANDATORY` - rather than `PostingService.reverse`, which
                            // opens a boundary transaction of its own and would be refused inside
                            // this one. Marking the boundary's own transaction rollback-only is
                            // what makes the abandonment real rather than simulated: it is the
                            // transaction the reversal actually wrote in, and the one holding the
                            // advisory key the waiter below is parked on.
                            postings.execute("An abandoned reversal") {
                                reversals.reverse(
                                    fx.command(tenant, original.journalEntryId, reason = "Aborted"),
                                )
                                reversalApplied.countDown()
                                assertTrue(
                                    releaseRollback.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS),
                                )
                                abandonTransaction()
                            }
                        }
                    }
                assertTrue(reversalApplied.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS))

                val waiter =
                    executor.submit<PostingReceipt> {
                        fx
                            .inContext(tenant, tenant.checker) {
                                postingService.reverse(
                                    fx.command(tenant, original.journalEntryId, reason = "Retry"),
                                )
                            }.also { waiterReturned.set(true) }
                    }

                probe.awaitBlockedOnAdvisoryKey(
                    AdvisoryLockNamespace.ACCOUNTING_JOURNAL_REVERSAL,
                    reversalKey,
                )
                assertFalse(
                    waiterReturned.get(),
                    "the second reverser returned before the first rolled back, so it never " +
                        "waited on the abandoned attempt this scenario is about",
                )

                releaseRollback.countDown()
                abandoned.get(FUTURE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                waiter.get(FUTURE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            }

        assertEquals(
            1,
            fx.reversalsOf(tenant, original.journalEntryId),
            "the abandoned attempt left nothing behind and the waiter wrote the one reversal",
        )
        assertEquals(
            original.journalEntryId,
            assertNotNull(journals.findJournalEntry(tenant.organisationId, winner.journalEntryId))
                .reversesJournalEntryId,
            "the surviving reversal is the waiter's, and it reverses the original",
        )
    }

    /**
     * Marks the transaction [PostingTransactionBoundary] opened rollback-only, from inside its
     * lambda.
     *
     * The boundary hands the work no `TransactionStatus`, on purpose - it owns the transaction so
     * that it alone can retry it - so a scenario that needs the transaction abandoned rather than
     * committed reaches the status the same way any Spring-advised method would.
     */
    private fun abandonTransaction() =
        TransactionAspectSupport.currentTransactionStatus().setRollbackOnly()

    /** Holds the journal-reversal advisory key open until [release], so a reverser parks on it. */
    private fun holdReversalKey(
        objectId: Int,
        held: CountDownLatch,
        release: CountDownLatch,
    ) {
        transactions.execute {
            fx.takeReversalLock(objectId)
            held.countDown()
            assertTrue(release.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS))
        }
    }

    /** Submits one racing reversal, capturing its refusal rather than letting it escape. */
    private fun ExecutorService.submitReversal(
        tenant: JournalReversalFixture.Tenant,
        journalEntryId: UUID,
    ) = submit<Result<PostingReceipt>> {
        runCatching {
            fx.inContext(tenant, tenant.checker) {
                postingService.reverse(fx.command(tenant, journalEntryId, reason = "Race"))
            }
        }
    }

    /** Unwraps the executor's own wrapper so the caller sees the failure the service raised. */
    private fun Future<Result<PostingReceipt>>.outcome() =
        try {
            get(FUTURE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (ex: ExecutionException) {
            Result.failure(ex.cause ?: ex)
        }

    private companion object {
        const val LATCH_TIMEOUT_SECONDS = 10L
        const val FUTURE_TIMEOUT_SECONDS = 60L
    }
}
