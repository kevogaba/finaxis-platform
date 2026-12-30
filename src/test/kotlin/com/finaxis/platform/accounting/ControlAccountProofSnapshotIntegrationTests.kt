package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.ControlAccountReconciliationFixture.Companion.MAKER
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.reconciliation.ControlAccountReconciliationService
import com.finaxis.platform.accounting.application.reconciliation.ReconciliationStatus
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The proof's snapshot contract against PostgreSQL (#46): both sides of a proof read one snapshot,
 * a posting committing between the two reads changes neither, a proof refuses to run inside a
 * transaction whose snapshot can move, and a proof runs inside an outer serializable one.
 *
 * Split out of [ControlAccountReconciliationIntegrationTests] (#405), which keeps the proof run,
 * over the same fixture and application context.
 */
@Import(
    PostgresTestConfiguration::class,
    ControlAccountReconciliationTestProviders::class,
)
@SpringBootTest
// Makes no request; this only shares the context of
// ReconciliationApiIntegrationTests.
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class ControlAccountProofSnapshotIntegrationTests(
    private val reconciliation: ControlAccountReconciliationService,
    private val savings: FakeSavingsLedger,
    private val transactionManager: PlatformTransactionManager,
    dsl: DSLContext,
    engine: PostingEngine,
    postings: PostingTransactionBoundary,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val fx =
        ControlAccountReconciliationFixture(
            dsl,
            engine,
            postings,
            reconciliation,
            TenantAdminOrganisationFixture(organisationProvisioningService, dsl),
            JournalSchemaFixture(dsl),
        )

    /**
     * For the proof, never for a posting: the refusal scenarios need a transaction the guard will
     * reject, which is precisely what a template opened at the server default is.
     */
    private val transactions = TransactionTemplate(transactionManager)

    /** The provider bean is shared, so one test's interleaving must not reach the next. */
    @BeforeEach
    fun resetProvider() {
        savings.reset()
    }

    @Test
    fun `both sides of a proof read one snapshot, and the provider is told which`() {
        val tenant = fx.provisionTenant("control-snapshot")
        fx.post(tenant, "dep-1", "500.00")
        savings.balance = BigDecimal("-500.00")

        val run = withRequestContext { reconciliation.run(fx.runCommand(tenant)) }
        assertEquals(ReconciliationStatus.MATCHED, run.status)

        // The provider ran inside accounting's own transaction, so it inherited the snapshot the
        // general-ledger aggregate was read from - which is only a guarantee if that transaction's
        // snapshot cannot move under it. READ COMMITTED here would mean the two numbers the row
        // records were never true at the same instant.
        assertEquals("repeatable read", savings.observedIsolation)

        // And it was handed a snapshot identity it could adopt had it read elsewhere. Exported
        // snapshots are opaque, so the contract is that one exists and is not blank.
        val query = assertNotNull(savings.lastQuery)
        assertTrue(query.snapshotId.isNotBlank(), "the provider was given a snapshot to adopt")
        assertEquals(tenant.organisationId, query.organisationId)
        assertEquals(ControlSubledgerKind.ACCRUED_INTEREST_RECEIVABLE, query.kind)

        // And the run row says which snapshot it was, so the evidence describes its own
        // provenance rather than asking a reader to take the two numbers on trust.
        assertEquals(query.snapshotId, run.detail["snapshotId"])
    }

    /**
     * The regression the whole snapshot contract exists for.
     *
     * A sub-ledger that moves in lockstep with its control account is always reconciled - unless
     * the two sides are read at different instants. A posting committing between them is then
     * counted by whichever side read later, and the run records a difference that was never true.
     * With one snapshot the interleaved posting is invisible to both sides, and the proof still
     * matches; under `READ COMMITTED` this test records a `BREAK` of exactly the amount that
     * committed mid-proof.
     */
    @Test
    fun `a posting committing between the two reads changes neither side of the proof`() {
        val tenant = fx.provisionTenant("control-straddle")
        fx.post(tenant, "dep-1", "1000.00")
        savings.mirrorsAccount = tenant.controlAccountId
        savings.duringAggregate = { fx.postFromAnotherThread(tenant, "dep-straddle", "500.00") }

        val run = withRequestContext { reconciliation.run(fx.runCommand(tenant)) }

        assertEquals(ReconciliationStatus.MATCHED, run.status)
        assertEquals(BigDecimal("-1000.000000"), run.glBalance)
        assertEquals(BigDecimal("-1000.000000"), run.subledgerBalance)

        // The interleaved posting is real and committed - it simply belongs to a later proof.
        savings.duringAggregate = null
        val after = withRequestContext { reconciliation.run(fx.runCommand(tenant)) }
        assertEquals(BigDecimal("-1500.000000"), after.glBalance)
        assertEquals(ReconciliationStatus.MATCHED, after.status)
    }

    /**
     * A published error code nothing can raise is worse than no code at all.
     *
     * Spring drops a declared isolation level without a word when the method joins a transaction
     * that is already open, so `@Transactional(isolation = REPEATABLE_READ)` is a request and not
     * a guarantee. `ProofSnapshot` asks PostgreSQL what is actually in force; this is the call that
     * proves the refusal fires rather than a torn proof being recorded as evidence.
     */
    @Test
    fun `a proof refuses to run inside a transaction whose snapshot can move under it`() {
        val tenant = fx.provisionTenant("control-outer-transaction")

        val failure =
            assertFailsWith<ConflictException> {
                transactions.execute {
                    withRequestContext { reconciliation.run(fx.runCommand(tenant)) }
                }
            }

        assertEquals(PostingErrorCodes.SNAPSHOT_ISOLATION_UNAVAILABLE, failure.code)
        assertEquals(0, fx.runRowCount(tenant), "a refused proof records no evidence")
    }

    /**
     * The guard asks for a stable snapshot, not for one named level.
     *
     * `SERIALIZABLE` holds one snapshot for the life of the transaction as `REPEATABLE READ` does,
     * and adds predicate locking on top; refusing it would reject a caller whose guarantee is
     * strictly stronger than the one the proof demands - and a tenant who raised the isolation of
     * the whole application, which #108 proposes doing, would find reconciliation the one thing
     * that stopped working.
     */
    @Test
    fun `a proof runs inside an outer serializable transaction`() {
        val tenant = fx.provisionTenant("control-outer-serializable")
        savings.balance = BigDecimal.ZERO
        val serializable =
            TransactionTemplate(transactionManager).apply {
                isolationLevel = TransactionDefinition.ISOLATION_SERIALIZABLE
            }

        val run =
            serializable.execute {
                withRequestContext { reconciliation.run(fx.runCommand(tenant)) }
            }

        assertEquals(ReconciliationStatus.MATCHED, run.status)
    }
}
