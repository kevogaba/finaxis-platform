package com.finaxis.platform.regulatory.application.packs

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.REGULATORY_PACK_VERSION
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.regulatory.application.bindings.BindingDecisionCommand
import com.finaxis.platform.regulatory.application.bindings.RequestBindingChangeCommand
import com.finaxis.platform.regulatory.application.bindings.TenantBindingChangeService
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.bindings.RegulatoryBindingTestSupport
import com.finaxis.platform.regulatory.domain.RegulatoryBindingStatus
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.PackDraft
import org.jooq.DSLContext
import org.jooq.TransactionalRunnable
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs

/**
 * The race between a version's approval and a binding's activation on one pack (#512, ADR 0060,
 * decision J's upgrade): the approval takes the pack `FOR NO KEY UPDATE`, a binding activation
 * takes it `FOR SHARE`, so the two exclude each other. Each test holds one act open after it has
 * taken the pack lock, observes the other act waiting on that lock in `pg_stat_activity`, then
 * releases the holder and asserts the interleaving's outcome.
 *
 * The holder is a row lock taken by the owner on a connection of its own: the business date for
 * the binding (which the binding takes after its pack lock), and the predecessor version for the
 * approval (which it takes after its pack lock). Market `XQ` and the reserved years 2053 to 2058;
 * every test uses its own pack and tenants, so the shared database holds no collision.
 *
 * Dependency: the waits are matched on the text of the pack's lock statement in `pg_stat_activity`,
 * so that statement must stay under the server's `track_activity_query_size` (1,024 bytes by
 * default). Its `for no key update` or `for share` tail is then visible; a longer statement would
 * truncate the tail and the wait would never be seen. The predecessor read is matched on its table
 * name alone for that reason.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PackVersionBindingRaceIntegrationTests(
    private val decisions: PackVersionDecisionService,
    organisations: OrganisationProvisioningService,
    database: IsolatedPostgresDatabase,
    dsl: DSLContext,
) {
    // Field-injected to keep the constructor within detekt's parameter budget (test precedent).
    @Autowired
    private lateinit var proposals: PackVersionProposalService

    @Autowired
    private lateinit var bindings: TenantBindingChangeService

    @Autowired
    private lateinit var policy: RegulatoryPolicy

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    private val ownerDsl: DSLContext = database.ownerDsl
    private val actors = TenantAdminOrganisationFixture(organisations, ownerDsl)
    private val schema = RegulatorySchemaFixture(ownerDsl, ownerDsl)
    private val support = RegulatoryBindingTestSupport(dsl, ownerDsl)
    private val pool: ExecutorService = Executors.newFixedThreadPool(THREADS)

    @AfterEach
    fun stopPool() {
        pool.shutdownNow()
    }

    @Test
    fun `a binding activation that holds its pack lock makes the approval wait, then refuses it`() {
        val pack = freshPack()
        val maker = actors.createPlatformOperator("race-maker-${uuidV7()}")
        val checker = actors.createPlatformOperator("race-version-checker-${uuidV7()}")
        val requester = actors.createPlatformOperator("race-requester-${uuidV7()}")
        val approver = actors.createPlatformOperator("race-binding-approver-${uuidV7()}")
        val tenant = support.insertOrganisation(market = MARKET, status = ACTIVE)
        support.insertBusinessDate(tenant, BOUND_ON)
        val binding =
            bindings.request(
                RequestBindingChangeCommand(requester, tenant, pack.packCode, effectiveFrom = null),
            )
        val version = proposeAndSubmit(maker, pack, EFFECTIVE_FROM)

        val holder = holdRowLock { it.lockBusinessDateOf(tenant) }
        try {
            val activation =
                submit { approveBinding(approver, tenant, binding.id) }
            awaitWaitingOn(activation, "business_date", "for share")

            val approval = submit { approveVersion(checker, version.id) }
            awaitWaitingOn(approval, "for no key update")
            assertFalse(approval.isDone)
            assertEquals(RegulatoryPackVersionStatus.PENDING_APPROVAL, statusOf(version.id))

            holder.release()
            assertEquals(
                RegulatoryBindingStatus.ACTIVE,
                activation.get(WAIT_SECONDS, TimeUnit.SECONDS).status,
            )
            val refusal = assertIs<InvalidOperationException>(failureOf(approval))
            assertEquals(RegulatoryPackVersionErrors.EFFECTIVE_FROM_NOT_FUTURE, refusal.code)
            assertEquals(RegulatoryPackVersionStatus.PENDING_APPROVAL, statusOf(version.id))
        } finally {
            holder.close()
        }
    }

    @Test
    fun `a version approval that holds its pack lock makes the activation wait, then sees it`() {
        val pack = freshPack()
        val maker = actors.createPlatformOperator("race-maker-${uuidV7()}")
        val checker = actors.createPlatformOperator("race-version-checker-${uuidV7()}")
        val requester = actors.createPlatformOperator("race-requester-${uuidV7()}")
        val approver = actors.createPlatformOperator("race-binding-approver-${uuidV7()}")
        val predecessor = approvedVersion(maker, checker, pack, PREDECESSOR_FROM)
        val version = proposeAndSubmit(maker, pack, EFFECTIVE_FROM)
        val tenant = support.insertOrganisation(market = MARKET, status = ACTIVE)
        support.insertBusinessDate(tenant, BOUND_ON)
        val binding =
            bindings.request(
                RequestBindingChangeCommand(requester, tenant, pack.packCode, effectiveFrom = null),
            )

        val held = AtomicInteger()
        val holder = holdRowLock { held.set(it.lockVersion(predecessor.id)) }
        check(held.get() == 1) { "the predecessor ${predecessor.id} is not locked: ${held.get()}" }
        check(statusOf(predecessor.id) == RegulatoryPackVersionStatus.APPROVED) {
            "the predecessor is ${statusOf(predecessor.id)}"
        }
        try {
            val approval = submit { approveVersion(checker, version.id) }
            // pg_stat_activity truncates the statement, so its `for update` tail is not visible.
            // The table name alone identifies the approval's predecessor read: the only waiter.
            awaitWaitingOn(approval, "regulatory_pack_version")

            val activation =
                submit { approveBinding(approver, tenant, binding.id) }
            awaitWaitingOn(activation, "regulatory_pack", "for share")
            assertFalse(activation.isDone)

            holder.release()
            assertEquals(
                RegulatoryPackVersionStatus.APPROVED,
                approval.get(WAIT_SECONDS, TimeUnit.SECONDS).status,
            )
            assertEquals(
                RegulatoryBindingStatus.ACTIVE,
                activation.get(WAIT_SECONDS, TimeUnit.SECONDS).status,
            )
            assertEquals(RegulatoryPackVersionStatus.APPROVED, statusOf(version.id))
            assertEquals(version.id, policy.forTenant(tenant, BOUND_ON).packVersionId)
        } finally {
            holder.close()
        }
    }

    @Test
    fun `approval refuses an outer repeatable read or serializable transaction, then approves`() {
        val pack = freshPack()
        val maker = actors.createPlatformOperator("race-maker-${uuidV7()}")
        val checker = actors.createPlatformOperator("race-version-checker-${uuidV7()}")
        val version = proposeAndSubmit(maker, pack, EFFECTIVE_FROM)

        val outerLevels =
            listOf(
                TransactionDefinition.ISOLATION_REPEATABLE_READ,
                TransactionDefinition.ISOLATION_SERIALIZABLE,
            )
        for (level in outerLevels) {
            val template = TransactionTemplate(transactionManager).apply { isolationLevel = level }
            assertFailsWith<IllegalStateException> {
                template.execute { approveVersion(checker, version.id) }
            }
            assertEquals(RegulatoryPackVersionStatus.PENDING_APPROVAL, statusOf(version.id))
        }

        assertEquals(
            RegulatoryPackVersionStatus.APPROVED,
            approveVersion(checker, version.id).status,
        )
    }

    /** Proposes [pack] from [effectiveFrom] and submits it: the maker's two acts. */
    private fun proposeAndSubmit(
        maker: UUID,
        pack: PackRef,
        effectiveFrom: LocalDate,
    ): RegulatoryPackVersion {
        val draft =
            withRequestContext {
                proposals.propose(
                    ProposePackVersionCommand(
                        maker,
                        pack.id,
                        effectiveFrom,
                        "Summary",
                        PackVersionTestSupport.everyClassSet(pack.licenceClass),
                    ),
                )
            }
        return withRequestContext { proposals.submit(SubmitPackVersionCommand(maker, draft.id)) }
    }

    /** Proposes, submits and approves a version of [pack] from [effectiveFrom]. */
    private fun approvedVersion(
        maker: UUID,
        checker: UUID,
        pack: PackRef,
        effectiveFrom: LocalDate,
    ): RegulatoryPackVersion {
        val pending = proposeAndSubmit(maker, pack, effectiveFrom)
        return approveVersion(checker, pending.id)
    }

    private fun approveBinding(
        approver: UUID,
        tenant: UUID,
        bindingId: UUID,
    ) = withRequestContext {
        bindings.approve(BindingDecisionCommand(approver, tenant, bindingId))
    }

    private fun approveVersion(
        checker: UUID,
        versionId: UUID,
    ): RegulatoryPackVersion =
        withRequestContext {
            decisions.approve(ApprovePackVersionCommand(checker, versionId))
        }

    /**
     * Runs [act] on the pool, so that it can block on a lock the test holds. Its failure is kept
     * in the future, and read by [failureOf].
     */
    private fun <T> submit(act: () -> T): Future<T> = pool.submit(Callable { act() })

    private fun <T> failureOf(future: Future<T>): Throwable {
        val outcome = runCatching { future.get(WAIT_SECONDS, TimeUnit.SECONDS) }
        return checkNotNull(outcome.exceptionOrNull()) { "the act succeeded, and was not refused" }
            .let { (it as? java.util.concurrent.ExecutionException)?.cause ?: it }
    }

    /**
     * Takes a row lock with [lock] on a connection of the owner's, and holds it until
     * [HeldLock.release] is called. Returns once the lock is granted.
     */
    private fun holdRowLock(lock: (DSLContext) -> Unit): HeldLock {
        val acquired = CountDownLatch(1)
        val release = CountDownLatch(1)
        val done =
            pool.submit {
                ownerDsl.transaction(
                    TransactionalRunnable { configuration ->
                        lock(configuration.dsl())
                        acquired.countDown()
                        check(release.await(HOLD_SECONDS, TimeUnit.SECONDS)) {
                            "the held lock was never released"
                        }
                    },
                )
            }
        check(acquired.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "the lock was never granted" }
        return HeldLock(release, done)
    }

    /** A held row lock: [release] lets its transaction commit, [close] makes sure it has. */
    private class HeldLock(
        private val latch: CountDownLatch,
        private val done: Future<*>,
    ) {
        fun release() {
            latch.countDown()
            done.get(WAIT_SECONDS, TimeUnit.SECONDS)
        }

        fun close() {
            latch.countDown()
            done.cancel(true)
        }
    }

    private fun DSLContext.lockBusinessDateOf(organisationId: UUID) {
        select(BUSINESS_DATE.ORGANISATION_ID)
            .from(BUSINESS_DATE)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisationId))
            .forUpdate()
            .fetch()
    }

    private fun DSLContext.lockVersion(versionId: UUID): Int =
        select(REGULATORY_PACK_VERSION.ID)
            .from(REGULATORY_PACK_VERSION)
            .where(REGULATORY_PACK_VERSION.ID.eq(versionId))
            .forUpdate()
            .fetch()
            .size

    /**
     * Waits until a session of this database is blocked on a lock whose statement contains every
     * one of [fragments] (case-insensitive), so the test knows the act has reached that lock.
     */
    private fun awaitWaitingOn(
        act: Future<*>,
        vararg fragments: String,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        val predicate = fragments.joinToString(" and ") { "query ilike ?" }
        val sql =
            "select 1 from pg_catalog.pg_stat_activity " +
                "where datname = pg_catalog.current_database() " +
                "and wait_event_type = 'Lock' and $predicate"
        val patterns = fragments.map { "%$it%" }.toTypedArray()
        while (ownerDsl.fetch(sql, *patterns).isEmpty()) {
            check(!act.isDone) {
                "the act finished without waiting on ${fragments.toList()}: " +
                    runCatching { act.get() }.toString()
            }
            if (System.nanoTime() >= deadline) {
                val sessions =
                    ownerDsl
                        .fetch(
                            "select pid, state, wait_event_type, wait_event, " +
                                "left(query, 120) as q from pg_catalog.pg_stat_activity " +
                                "where datname = pg_catalog.current_database() " +
                                "and state <> 'idle'",
                        ).map { it.intoMap() }
                error(
                    "no session waits on ${fragments.toList()}, act done=${act.isDone}: $sessions",
                )
            }
            Thread.sleep(POLL_MILLIS)
        }
    }

    private fun statusOf(versionId: UUID): RegulatoryPackVersionStatus =
        RegulatoryPackVersionStatus.valueOf(
            checkNotNull(
                ownerDsl
                    .select(REGULATORY_PACK_VERSION.STATUS)
                    .from(REGULATORY_PACK_VERSION)
                    .where(REGULATORY_PACK_VERSION.ID.eq(versionId))
                    .fetchSingle()
                    .value1(),
            ),
        )

    /** Writes a fresh pack of [MARKET] with its own licence class, as the owner. */
    private fun freshPack(): PackRef {
        val licenceClass = "L" + uuidV7().toString().takeLast(12).uppercase()
        val id =
            schema.insertPackRow(
                PackDraft(marketCode = MARKET, regulator = REGULATOR, licenceClass = licenceClass),
            )
        return PackRef(id, licenceClass, "$MARKET-$REGULATOR-$licenceClass")
    }

    /** One pack, as the race tests address it. */
    private data class PackRef(
        val id: UUID,
        val licenceClass: String,
        val packCode: String,
    )

    private companion object {
        const val MARKET = "XQ"
        const val REGULATOR = "R512R"
        const val ACTIVE = "ACTIVE"
        const val THREADS = 3
        const val WAIT_SECONDS = 300L
        const val HOLD_SECONDS = 600L
        const val POLL_MILLIS = 20L
        val PREDECESSOR_FROM: LocalDate = LocalDate.of(2053, 1, 1)
        val EFFECTIVE_FROM: LocalDate = LocalDate.of(2056, 6, 1)
        val BOUND_ON: LocalDate = LocalDate.of(2057, 3, 10)
    }
}
