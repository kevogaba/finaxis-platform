package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.schema.JournalProofQueries
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.LockOverlapProbe
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.REFERENCE_SEQUENCE
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.test.context.TestConstructor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The journal number stays gapless and unique when many postings of one tenant really overlap
 * (PST-12).
 *
 * Every posting of a tenant updates the one `reference_sequence` row, so overlapping postings at
 * `SERIALIZABLE` abort with `40001` and are re-run by the boundary's retry. Gaplessness rests on a
 * claim - a number allocated by a transaction that then aborts is handed back - and until now the
 * suites ran at most two racers, so no test saw the claim hold across many aborts and retries.
 *
 * Eight postings, one holder and seven contenders, all against one tenant:
 *
 * - the holder allocates number 1 and is held open **uncommitted**, and the probe waits until a
 *   contender is observably blocked behind it, so at least one posting is certain to abort when the
 *   holder commits and to be re-run. A test that merely started eight threads together could
 *   degrade to eight sequential postings and pass with a counter that leaks numbers on abort;
 * - a contender that spends its whole retry budget (five attempts) is re-submitted by its caller,
 *   as a client would, which is why [attempts] is asserted to exceed the number of postings;
 * - the end state is read three ways: the entry numbers themselves, the counter row, and the two
 *   operator proof queries an operator would run (`journal-numbering-counter.sql` and
 *   `journal-numbering-gaps.sql`), so the queries are exercised against a ledger that has actually
 *   been through contention.
 *
 * Eight and not sixteen, because HikariCP is at its unconfigured default of ten connections and
 * every posting holds one for its whole transaction; the holder, seven contenders and the probe
 * make nine.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PostingNumberingConcurrencyIntegrationTests(
    private val engine: PostingEngine,
    private val boundary: PostingTransactionBoundary,
    private val dsl: DSLContext,
    jdbcTemplate: JdbcTemplate,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val fx =
        JournalReversalFixture(
            dsl,
            engine,
            TenantAdminOrganisationFixture(organisationProvisioningService, dsl),
            JournalSchemaFixture(dsl),
            boundary,
        )
    private val probe = LockOverlapProbe(dsl)
    private val proofs = JournalProofQueries(NamedParameterJdbcTemplate(jdbcTemplate))

    @Test
    fun `eight overlapping postings of one tenant are numbered exactly one to eight`() {
        val tenant = fx.provisionTenant("numbering-concurrent")
        val attempts = AtomicInteger()

        val receipts = postOverlapping(tenant, attempts)

        assertTrue(
            attempts.get() > POSTINGS,
            "no posting was ever re-run (${attempts.get()} attempts for $POSTINGS postings), so " +
                "the contention this test is about never produced an abort",
        )
        assertNumberedOneToEight(tenant, receipts)
    }

    /**
     * Eight postings of [tenant]: one holds number one open and uncommitted until the probe sees a
     * contender blocked behind it, the other seven contend. Returns every receipt, the holder's
     * first.
     */
    private fun postOverlapping(
        tenant: JournalReversalFixture.Tenant,
        attempts: AtomicInteger,
    ): List<PostingReceipt> {
        val holderApplied = CountDownLatch(1)
        val releaseHolder = CountDownLatch(1)
        val holderPid = AtomicInteger()

        return Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            val holder =
                executor.submit<PostingReceipt> {
                    fx.inContext(tenant, JournalReversalFixture.MAKER) {
                        boundary.execute("The holder of number one") {
                            attempts.incrementAndGet()
                            fx.postExplicit(tenant, "num-0", "10.00").also {
                                holderPid.set(probe.currentBackendPid())
                                holderApplied.countDown()
                                assertTrue(releaseHolder.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                            }
                        }
                    }
                }
            assertTrue(holderApplied.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))

            val contenders =
                (1 until POSTINGS).map { index ->
                    executor.submit<PostingReceipt> { contend(tenant, "num-$index", attempts) }
                }
            // At least one contender is parked on the holder's uncommitted counter row, so it is
            // certain to abort with 40001 once the holder commits.
            probe.awaitBlockedBehind(holderPid.get())
            releaseHolder.countDown()
            (listOf(holder) + contenders).map { it.get(FUTURE_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
        }
    }

    /** The end state, read three ways: the numbers, the counter row and the operator proofs. */
    private fun assertNumberedOneToEight(
        tenant: JournalReversalFixture.Tenant,
        receipts: List<PostingReceipt>,
    ) {
        assertEquals(
            (1L..POSTINGS).toList(),
            dsl
                .select(JOURNAL_ENTRY.ENTRY_NUMBER)
                .from(JOURNAL_ENTRY)
                .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(tenant.organisationId))
                .orderBy(JOURNAL_ENTRY.ENTRY_NUMBER)
                .fetch(JOURNAL_ENTRY.ENTRY_NUMBER),
            "every number from one to $POSTINGS, once: no gap and no duplicate after the aborts",
        )
        assertEquals(
            (1..POSTINGS).map { it.toString() }.toSet(),
            receipts.map { it.journalReference }.toSet(),
            "each caller's receipt names the number its own journal committed under",
        )
        assertEquals(
            POSTINGS + 1L,
            dsl
                .select(REFERENCE_SEQUENCE.NEXT_VALUE)
                .from(REFERENCE_SEQUENCE)
                .where(REFERENCE_SEQUENCE.ORGANISATION_ID.eq(tenant.organisationId))
                .and(REFERENCE_SEQUENCE.SEQUENCE_CODE.eq("JOURNAL"))
                .fetchOne(REFERENCE_SEQUENCE.NEXT_VALUE),
            "the counter holds the next number to hand out: nothing burnt by an aborted attempt",
        )
        assertEquals(emptyList(), proofs.numberingCounter(tenant.organisationId))
        assertEquals(emptyList(), proofs.numberingGaps(tenant.organisationId))
    }

    /**
     * One contender's posting, submitted again as a client would when the boundary reports that it
     * spent its whole retry budget. The re-submission is safe because an exhausted posting rolled
     * back completely, which is the property under test.
     */
    private fun contend(
        tenant: JournalReversalFixture.Tenant,
        reference: String,
        attempts: AtomicInteger,
    ): PostingReceipt {
        repeat(CLIENT_RESUBMISSIONS) {
            try {
                return fx.inContext(tenant, JournalReversalFixture.MAKER) {
                    boundary.execute("A contender for the next number") {
                        attempts.incrementAndGet()
                        fx.postExplicit(tenant, reference, "10.00")
                    }
                }
            } catch (exhausted: ConflictException) {
                if (exhausted.code != PostingErrorCodes.POSTING_RETRIES_EXHAUSTED) {
                    throw exhausted
                }
            }
        }
        throw AssertionError("$reference never committed in $CLIENT_RESUBMISSIONS submissions")
    }

    private companion object {
        const val POSTINGS = 8
        const val CLIENT_RESUBMISSIONS = 20
        const val TIMEOUT_SECONDS = 20L
        const val FUTURE_TIMEOUT_SECONDS = 120L
    }
}
