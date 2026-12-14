package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.application.manual.ManualJournalTransitionCommand
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.reconciliation.ControlAccountReconciliationService
import com.finaxis.platform.accounting.application.reconciliation.RunReconciliationCommand
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FakeProductSubledger
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.accounting.support.FoundationAtomicityProbes
import com.finaxis.platform.accounting.support.PostingTenantFixture
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.foundation.ViewCoupledGrants
import com.finaxis.platform.jooq.tables.references.API_IDEMPOTENCY_RECORD
import com.finaxis.platform.jooq.tables.references.CONTROL_ACCOUNT_RECONCILIATION_RUN
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import jakarta.validation.Valid
import jakarta.validation.constraints.NotNull
import org.aspectj.lang.ProceedingJoinPoint
import org.aspectj.lang.annotation.Around
import org.aspectj.lang.annotation.Aspect
import org.jooq.DSLContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.dao.ConcurrencyFailureException
import org.springframework.dao.PessimisticLockingFailureException
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.TestConstructor
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.post
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An `@IdempotentMutation(transaction = SERIALIZABLE)` route over the accounting write paths that
 * own their isolation (#358): the posting boundary opens the transaction and retries it, the
 * idempotency executor joins it, and the controller body runs inside both.
 *
 * The route is test-only ([SerializableIdempotencyTestController]); no production accounting
 * controller exists until #52. Each test installs what the route's body does, so one route proves
 * the mechanism for a product posting, a reversal, a manual-journal approval and a reconciliation
 * run. Every scenario goes through MockMvc, so the real filter, method security, aspect, executor,
 * store and boundary run exactly as they will for #52's controllers.
 */
@Import(
    PostgresTestConfiguration::class,
    ControlAccountReconciliationTestProviders::class,
    SerializableIdempotencyTestController::class,
    PostingAttemptRecorder::class,
)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class SerializableIdempotentMutationIntegrationTests(
    private val mockMvc: MockMvc,
    private val dsl: DSLContext,
    private val transactionManager: PlatformTransactionManager,
    private val postingService: PostingService,
    private val manual: ManualJournalService,
    private val reconciliation: ControlAccountReconciliationService,
    private val savings: FakeSavingsLedger,
    postingBoundary: PostingTransactionBoundary,
    engine: PostingEngine,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val posting =
        PostingTenantFixture(dsl, organisationProvisioningService, engine, ACTOR)
    private val reversals = JournalReversalFixture(dsl, engine, tenants, schema, postingBoundary)
    private val manualJournals = ManualJournalFixture(dsl, manual, tenants, schema)
    private val subledger = FakeProductSubledger(dsl)

    @BeforeEach
    fun reset() {
        SerializableIdempotencyTestController.reset()
        PostingAttemptRecorder.reset()
        savings.reset()
    }

    @AfterEach
    fun clearHandler() {
        SerializableIdempotencyTestController.handler = null
    }

    /**
     * The ordinary lost-response retry: the second request with the key is answered from the
     * stored response, and the idempotency row, the journal and the product's sub-ledger moved
     * once, all in the first request's transaction.
     */
    @Test
    fun `a replayed posting returns the stored response and moves every probe once`() {
        val tenant = productTenant("h2-replay")
        SerializableIdempotencyTestController.handler = { deposit(tenant, "dep-h2-replay") }
        val key = uuidV7()
        val harness = harness(tenant)

        lateinit var first: MvcResult
        harness.assertLeavesNoTrace(ONE_POSTING) { first = send(tenant.organisationId, key) }
        lateinit var second: MvcResult
        harness.assertLeavesNoTrace(emptyMap()) { second = send(tenant.organisationId, key) }

        assertEquals(HttpStatus.CREATED.value(), first.response.status)
        assertNull(first.response.getHeader(IdempotencyKeyFilter.IDEMPOTENCY_REPLAYED_HEADER))
        assertEquals(HttpStatus.CREATED.value(), second.response.status)
        assertEquals(
            "true",
            second.response.getHeader(IdempotencyKeyFilter.IDEMPOTENCY_REPLAYED_HEADER),
        )
        assertEquals(first.response.contentAsString, second.response.contentAsString)
        assertEquals(1, SerializableIdempotencyTestController.executions.get())
        assertEquals("COMPLETED", recordStatus(tenant.organisationId, key))
    }

    /**
     * ADR 0018 for the HTTP layer: a failure after the posting and the product's write leaves no
     * idempotency row, no journal and no sub-ledger movement - and therefore no stuck
     * `IN_PROGRESS` key, so the client's retry with the same key runs afresh.
     */
    @Test
    fun `a failure after the posting rolls back the key, the journal and the subledger`() {
        val tenant = productTenant("h2-rollback")
        val key = uuidV7()
        val harness = harness(tenant)
        SerializableIdempotencyTestController.handler = {
            deposit(tenant, "dep-h2-rollback")
            error(SIMULATED)
        }

        harness.assertLeavesNoTrace(emptyMap()) {
            assertEquals(
                HttpStatus.INTERNAL_SERVER_ERROR.value(),
                send(tenant.organisationId, key).response.status,
            )
        }

        SerializableIdempotencyTestController.handler = { deposit(tenant, "dep-h2-rollback") }
        harness.assertLeavesNoTrace(ONE_POSTING) {
            val retried = send(tenant.organisationId, key)
            assertEquals(HttpStatus.CREATED.value(), retried.response.status)
            assertNull(
                retried.response.getHeader(IdempotencyKeyFilter.IDEMPOTENCY_REPLAYED_HEADER),
            )
        }
    }

    /**
     * A serialization failure after the body has posted re-runs the attempt from acquisition.
     *
     * Each attempt reads its own key's row from inside its transaction before posting: both see
     * `IN_PROGRESS`, which the second can only do by having acquired the key again - the first
     * attempt's row rolled back with its journal. Had the retry sat below the executor, the second
     * attempt would have met the first one's uncommitted `IN_PROGRESS` row and answered `409`.
     */
    @Test
    fun `a serialization failure re-runs the whole attempt from acquisition`() {
        val tenant = productTenant("h2-retry")
        val key = uuidV7()
        val observedStatuses = ConcurrentLinkedQueue<String?>()
        SerializableIdempotencyTestController.handler = {
            observedStatuses.add(recordStatus(tenant.organisationId, key))
            val values = deposit(tenant, "dep-h2-retry")
            if (SerializableIdempotencyTestController.executions.get() == 1) {
                throw PessimisticLockingFailureException("simulated 40001 after the posting")
            }
            values
        }

        lateinit var result: MvcResult
        harness(tenant).assertLeavesNoTrace(ONE_POSTING) {
            result = send(tenant.organisationId, key)
        }

        assertEquals(HttpStatus.CREATED.value(), result.response.status)
        assertNull(result.response.getHeader(IdempotencyKeyFilter.IDEMPOTENCY_REPLAYED_HEADER))
        assertEquals(2, SerializableIdempotencyTestController.executions.get())
        assertEquals(2, PostingAttemptRecorder.attempts.get(), "one transaction per attempt")
        assertEquals(listOf("IN_PROGRESS", "IN_PROGRESS"), observedStatuses.toList())
        assertEquals("COMPLETED", recordStatus(tenant.organisationId, key))
    }

    /**
     * A route that loses every serialization race is answered `409` with the named code, and its
     * body names no controller or method (#388): the operation the boundary reports is generic,
     * since a class and method name are implementation detail a client has no use for.
     */
    @Test
    fun `an exhausted retry budget answers 409 without naming the controller or method`() {
        val tenant = productTenant("h2-exhausted")
        SerializableIdempotencyTestController.handler = {
            throw PessimisticLockingFailureException("simulated 40001 on every attempt")
        }

        val result = send(tenant.organisationId, uuidV7())

        assertEquals(HttpStatus.CONFLICT.value(), result.response.status)
        val body = result.response.contentAsString
        assertTrue(PostingErrorCodes.POSTING_RETRIES_EXHAUSTED in body, body)
        val method =
            SerializableIdempotencyTestController::class.java.getMethod(
                "mutate",
                SerializableRouteRequest::class.java,
            )
        listOf(method.declaringClass.simpleName, method.declaringClass.name, ".${method.name}")
            .forEach { name -> assertFalse(name in body, "the 409 body names $name: $body") }
    }

    /**
     * Two requests with one key, genuinely overlapping: the second is held polling the key's
     * advisory lock - with its `SERIALIZABLE` snapshot already taken - while the first has posted
     * and not committed. Once the first commits, the second's snapshot still shows no record, its
     * insert of the key is cancelled by PostgreSQL as a serialization failure (`40001`, not
     * `23505`: SSI, measured), and the boundary's retry takes a fresh snapshot that finds the
     * completed record and replays it. One financial effect, one stored response.
     */
    @Test
    fun `concurrent same-key requests produce one financial effect and one stored response`() {
        val tenant = productTenant("h2-concurrent")
        val key = uuidV7()
        val holderPid = AtomicInteger()
        val applied = CountDownLatch(1)
        val release = CountDownLatch(1)
        SerializableIdempotencyTestController.handler = {
            val values = deposit(tenant, "dep-h2-concurrent")
            holderPid.set((dsl.fetchValue("select pg_backend_pid()") as Number).toInt())
            applied.countDown()
            assertTrue(release.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            values
        }

        lateinit var first: MvcResult
        lateinit var second: MvcResult
        harness(tenant).assertLeavesNoTrace(ONE_POSTING) {
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val holder = executor.submit<MvcResult> { send(tenant.organisationId, key) }
                try {
                    assertTrue(applied.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    val contender = executor.submit<MvcResult> { send(tenant.organisationId, key) }
                    awaitPollingForTheKey(holderPid.get())
                    release.countDown()
                    first = holder.get(FUTURE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    second = contender.get(FUTURE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                } finally {
                    release.countDown()
                }
            }
        }

        assertEquals(HttpStatus.CREATED.value(), first.response.status)
        assertNull(first.response.getHeader(IdempotencyKeyFilter.IDEMPOTENCY_REPLAYED_HEADER))
        assertEquals(HttpStatus.CREATED.value(), second.response.status)
        assertEquals(
            "true",
            second.response.getHeader(IdempotencyKeyFilter.IDEMPOTENCY_REPLAYED_HEADER),
        )
        assertEquals(first.response.contentAsString, second.response.contentAsString)
        assertEquals(1, SerializableIdempotencyTestController.executions.get())
        assertTrue(
            PostingAttemptRecorder.failures.any { it is ConcurrencyFailureException },
            "the contender's first attempt must have lost on serialization and been retried: " +
                "${PostingAttemptRecorder.failures}",
        )
        assertEquals(3, PostingAttemptRecorder.attempts.get(), "holder 1, contender 2")
    }

    /**
     * The stored HTTP response answers a lost response with the reversal it made, before the
     * service runs. A new key for the same reversal reaches the service, which since PST-20
     * (#398) answers a retry of the same reversal with its receipt too, as the engine does for any
     * posting; a new key for a different reversal of the same journal (another asserted posting
     * date) is still refused `journal_already_reversed`.
     */
    @Test
    fun `a replayed reversal returns the original response, not journal_already_reversed`() {
        val tenant = reversals.provisionTenant("h2-reversal-${uuidV7()}")
        val original = reversals.postOriginal(tenant)
        SerializableIdempotencyTestController.handler = {
            reversals.inContext(tenant, tenant.checker) {
                receiptValues(
                    postingService.reverseInTransaction(
                        reversals.command(tenant, original.journalEntryId, reason = "Mis-keyed"),
                    ),
                )
            }
        }
        val key = uuidV7()

        val first = send(tenant.organisationId, key)
        val second = send(tenant.organisationId, key)
        assertReplayed(first, second)
        val freshKey = send(tenant.organisationId, uuidV7())
        assertEquals(HttpStatus.CREATED.value(), freshKey.response.status)
        assertNull(freshKey.response.getHeader(IdempotencyKeyFilter.IDEMPOTENCY_REPLAYED_HEADER))
        assertEquals(first.response.contentAsString, freshKey.response.contentAsString)
        SerializableIdempotencyTestController.handler = {
            reversals.inContext(tenant, tenant.checker) {
                receiptValues(
                    postingService.reverseInTransaction(
                        reversals.command(
                            tenant,
                            original.journalEntryId,
                            reason = "Mis-keyed",
                            dates = PostingDateRequest(postingDate = tenant.businessDate),
                        ),
                    ),
                )
            }
        }
        val different = send(tenant.organisationId, uuidV7())
        assertEquals(1, reversals.reversalsOf(tenant, original.journalEntryId))
        assertEquals(HttpStatus.CONFLICT.value(), different.response.status)
        assertTrue(
            different.response.contentAsString.contains(PostingErrorCodes.JOURNAL_ALREADY_REVERSED),
        )
    }

    /** A manual-journal approval posts once; its replay is the approval, not a state refusal. */
    @Test
    fun `a replayed manual-journal approval returns the original response`() {
        val tenant = manualJournals.provisionTenant("h2-manual-${uuidV7()}")
        val draft = manualJournals.create(tenant, ManualJournalFixture.MAKER, "100.00")
        manualJournals.submit(tenant, ManualJournalFixture.MAKER, draft.id)
        SerializableIdempotencyTestController.handler = {
            manualJournals.inContext(tenant, tenant.checker) {
                val approval =
                    manual.approveInTransaction(
                        ManualJournalTransitionCommand(
                            manualJournals.context(tenant, tenant.checker),
                            draft.id,
                            reason = "Reviewed",
                        ),
                    )
                receiptValues(approval.receipt) + ("draft_status" to approval.journal.status.name)
            }
        }
        val key = uuidV7()

        val first = send(tenant.organisationId, key)
        val second = send(tenant.organisationId, key)
        assertReplayed(first, second)
        val freshKey = send(tenant.organisationId, uuidV7())
        assertEquals(1, manualJournals.journalCount(tenant))
        assertEquals(HttpStatus.CONFLICT.value(), freshKey.response.status)
    }

    /**
     * A reconciliation run is a `REPEATABLE READ` proof that records evidence. Under the
     * `SERIALIZABLE` mode its snapshot guard is satisfied (a stronger level ranks above), its
     * replay returns the recorded run, and only a new key records a second one.
     */
    @Test
    fun `a replayed reconciliation run returns the original run`() {
        val tenant = posting.provisionTenant("h2-recon-${uuidV7()}")
        val control =
            schema.insertControlAccount(
                tenant.organisationId,
                "2100",
                "LIABILITY",
                ControlSubledgerKind.SAVINGS_DEPOSITS,
            )
        ViewCoupledGrants.grantDirectly(
            dsl,
            tenant.organisationId,
            ACTOR,
            AccountingPermissions.RECONCILIATION_RUN,
        )
        SerializableIdempotencyTestController.handler = {
            withRequestContext {
                val run =
                    reconciliation.run(
                        RunReconciliationCommand(
                            organisationId = tenant.organisationId,
                            actorId = ACTOR,
                            accountId = control,
                            asOfDate = tenant.businessDate,
                            branchId = null,
                        ),
                    )
                mapOf("run_id" to run.id.toString(), "status" to run.status.name)
            }
        }
        val key = uuidV7()

        val first = send(tenant.organisationId, key)
        val second = send(tenant.organisationId, key)

        assertReplayed(first, second)
        assertEquals(1, runRows(tenant.organisationId))
        assertEquals(
            HttpStatus.CREATED.value(),
            send(tenant.organisationId, uuidV7()).response.status,
        )
        assertEquals(2, runRows(tenant.organisationId), "a new key is a new proof")
    }

    private fun assertReplayed(
        first: MvcResult,
        second: MvcResult,
    ) {
        assertEquals(
            HttpStatus.CREATED.value(),
            first.response.status,
            first.response.contentAsString,
        )
        assertNull(first.response.getHeader(IdempotencyKeyFilter.IDEMPOTENCY_REPLAYED_HEADER))
        assertEquals(HttpStatus.CREATED.value(), second.response.status)
        assertEquals(
            "true",
            second.response.getHeader(IdempotencyKeyFilter.IDEMPOTENCY_REPLAYED_HEADER),
        )
        assertEquals(first.response.contentAsString, second.response.contentAsString)
        assertEquals(1, SerializableIdempotencyTestController.executions.get())
    }

    /**
     * Waits until another backend in this database is inside a transaction polling the key's
     * advisory lock while [holderPid] still holds it. The store polls `pg_try_advisory_xact_lock`
     * rather than blocking, so the wait shows in `pg_stat_activity`, not as an ungranted
     * `pg_locks` row; restricting to this context's own database keeps other suites out.
     */
    private fun awaitPollingForTheKey(holderPid: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LATCH_TIMEOUT_SECONDS)
        while (System.nanoTime() < deadline) {
            val polling =
                dsl.fetchValue(
                    "select count(*) from pg_stat_activity " +
                        "where datname = current_database() and pid not in (?, pg_backend_pid()) " +
                        "and xact_start is not null and query like '%pg_try_advisory_xact_lock%'",
                    holderPid,
                ) as Number
            if (polling.toInt() > 0) return
            Thread.onSpinWait()
        }
        error(
            "the contender never polled the key's lock while the holder was open: the two " +
                "requests did not overlap, and this scenario would pass without SSI",
        )
    }

    private fun deposit(
        tenant: PostingTenantFixture.Tenant,
        reference: String,
    ): Map<String, String> =
        posting.inContext(tenant) {
            posting
                .post(tenant, reference = reference)
                .also { receipt ->
                    if (!receipt.replayed) subledger.move(tenant.organisationId)
                }.let(::receiptValues)
        }

    private fun receiptValues(receipt: PostingReceipt) =
        mapOf(
            "journal_entry_id" to receipt.journalEntryId.toString(),
            "journal_reference" to receipt.journalReference,
        )

    private fun send(
        organisationId: UUID,
        key: UUID,
    ): MvcResult =
        mockMvc
            .post(SerializableIdempotencyTestController.PATH) {
                with(
                    jwt()
                        .jwt { it.subject("h2-actor") }
                        .authorities(SimpleGrantedAuthority(TEST_AUTHORITY)),
                )
                header("Idempotency-Key", key)
                contentType = MediaType.APPLICATION_JSON
                content = """{"organisation_id":"$organisationId"}"""
            }.andReturn()

    private fun productTenant(label: String) =
        posting.provisionTenant("$label-${uuidV7()}").also { subledger.seed(it.organisationId) }

    private fun harness(tenant: PostingTenantFixture.Tenant) =
        FinancialTransactionAtomicityFixture(
            dsl,
            transactionManager,
            listOf<AtomicityProbe>(
                FoundationAtomicityProbes.idempotencyRecordRows(tenant.organisationId),
                FoundationAtomicityProbes.postingRequestRows(tenant.organisationId),
                FoundationAtomicityProbes.journalEntryRows(tenant.organisationId),
                FoundationAtomicityProbes.journalLineRows(tenant.organisationId),
                FoundationAtomicityProbes.journalSequenceValue(tenant.organisationId),
                subledger.probe(tenant.organisationId),
            ),
            TransactionDefinition.ISOLATION_SERIALIZABLE,
        )

    private fun recordStatus(
        organisationId: UUID,
        key: UUID,
    ): String? =
        dsl
            .select(API_IDEMPOTENCY_RECORD.STATUS)
            .from(API_IDEMPOTENCY_RECORD)
            .where(API_IDEMPOTENCY_RECORD.SCOPE_ORGANISATION_ID.eq(organisationId))
            .and(API_IDEMPOTENCY_RECORD.IDEMPOTENCY_KEY.eq(key))
            .fetchOne(API_IDEMPOTENCY_RECORD.STATUS)

    private fun runRows(organisationId: UUID) =
        dsl.fetchCount(
            CONTROL_ACCOUNT_RECONCILIATION_RUN,
            CONTROL_ACCOUNT_RECONCILIATION_RUN.ORGANISATION_ID.eq(organisationId),
        )

    private companion object {
        /** The `V3` bootstrap administrator, the posting actor of [PostingTenantFixture]. */
        val ACTOR: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
        const val TEST_AUTHORITY = "test.write"
        const val SIMULATED = "simulated failure after the posting"
        const val LATCH_TIMEOUT_SECONDS = 20L
        const val FUTURE_TIMEOUT_SECONDS = 60L

        val ONE_POSTING =
            mapOf(
                "api_idempotency_record" to 1L,
                "posting_request" to 1L,
                "journal_entry" to 1L,
                "journal_line" to 2L,
                "reference_sequence[JOURNAL]" to 1L,
                FakeProductSubledger.PROBE_NAME to 1L,
            )
    }
}

/** The test route's body: the organisation whose idempotency scope the key is reserved in. */
data class SerializableRouteRequest(
    @field:NotNull val organisationId: UUID?,
)

/** Whatever the installed handler reports, as strings, so a replay is compared byte for byte. */
data class SerializableRouteResponse(
    val values: Map<String, String>,
)

/**
 * A test-only `SERIALIZABLE` idempotent route whose body each test installs. Not a production
 * controller: #52 adds those.
 */
@RestController
@RequestMapping(SerializableIdempotencyTestController.PATH)
class SerializableIdempotencyTestController {
    /** Runs the installed handler inside the boundary's transaction, once per attempt. */
    @PostMapping
    @PreAuthorize("hasAuthority('test.write')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.ORGANISATION_SELECTION,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @ResponseStatus(HttpStatus.CREATED)
    fun mutate(
        @Valid @RequestBody request: SerializableRouteRequest,
    ): SerializableRouteResponse {
        requireNotNull(request.organisationId)
        executions.incrementAndGet()
        return SerializableRouteResponse(checkNotNull(handler) { "no handler installed" }())
    }

    companion object {
        const val PATH = "/api/v1/accounting-idempotency-test/mutations"

        @Volatile
        var handler: (() -> Map<String, String>)? = null

        val executions = AtomicInteger()

        fun reset() {
            handler = null
            executions.set(0)
        }
    }
}

/** Counts the posting boundary's transactions and records what each failed attempt threw. */
@Aspect
class PostingAttemptRecorder {
    /** One call per attempt: the boundary's retry re-enters here for each. */
    @Around(
        "execution(* com.finaxis.platform.accounting.application.ledger." +
            "SerializablePostingTransaction.run(..))",
    )
    fun around(joinPoint: ProceedingJoinPoint): Any? {
        attempts.incrementAndGet()
        return try {
            joinPoint.proceed()
        } catch (failure: Throwable) {
            failures.add(failure)
            throw failure
        }
    }

    companion object {
        val attempts = AtomicInteger()
        val failures = ConcurrentLinkedQueue<Throwable>()

        fun reset() {
            attempts.set(0)
            failures.clear()
        }
    }
}
