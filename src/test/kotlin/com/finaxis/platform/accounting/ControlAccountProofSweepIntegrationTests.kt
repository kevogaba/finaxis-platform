package com.finaxis.platform.accounting

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ledger.LedgerPostingRequest
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.ledger.ResolvedLegs
import com.finaxis.platform.accounting.application.reconciliation.ControlAccountProofSweep
import com.finaxis.platform.accounting.application.reconciliation.ControlAccountReconciliationService
import com.finaxis.platform.accounting.application.reconciliation.ControlAccountScheduledProof
import com.finaxis.platform.accounting.application.reconciliation.ControlAccountSweepStore
import com.finaxis.platform.accounting.application.reconciliation.ForeignProofOutcome
import com.finaxis.platform.accounting.application.reconciliation.ForeignSweepCandidate
import com.finaxis.platform.accounting.application.reconciliation.ReconciliationStatus
import com.finaxis.platform.accounting.application.reconciliation.ResolveReconciliationCommand
import com.finaxis.platform.accounting.application.reconciliation.RunReconciliationCommand
import com.finaxis.platform.accounting.application.reconciliation.ScheduledProofOutcome
import com.finaxis.platform.accounting.application.reconciliation.SweepCandidate
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.AccountingAuditScan
import com.finaxis.platform.common.context.ActorContext
import com.finaxis.platform.common.context.BranchContext
import com.finaxis.platform.common.context.RequestContext
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.common.context.TenantContext
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.foundation.ViewCoupledGrants
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_YEAR
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.CONTROL_ACCOUNT_RECONCILIATION_RUN
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_DAILY_BALANCE
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import io.micrometer.core.instrument.MeterRegistry
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.test.context.TestPropertySource
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The scheduled proof sweep against PostgreSQL (#362): the real transaction, the real projection,
 * the real evidence rows.
 *
 * The deployment tolerance is **0.60** for this whole class, so every scenario also shows that a
 * configured tolerance changes nothing it should not: a 50.00 break is still a break, an exact
 * match is still exact, and only a difference inside the tolerance is accepted - and audited.
 *
 * The sub-ledger is a test [SubledgerProofProvider] whose answer each test sets, the same seam a
 * real savings module will implement.
 */
@TestPropertySource(properties = ["finaxis.accounting.reconciliation-tolerance=0.60"])
@Import(
    PostgresTestConfiguration::class,
    ControlAccountProofSweepIntegrationTests.TestProviders::class,
)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class ControlAccountProofSweepIntegrationTests(
    private val sweep: ControlAccountProofSweep,
    private val scheduledProof: ControlAccountScheduledProof,
    private val sweepStore: ControlAccountSweepStore,
    private val reconciliation: ControlAccountReconciliationService,
    private val rollover: AccountingDayRollover,
    private val readiness: AccountingCloseReadiness,
    private val engine: PostingEngine,
    private val postings: PostingTransactionBoundary,
    private val savings: SweepSavingsProvider,
    private val meters: MeterRegistry,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val json = ObjectMapper()

    @TestConfiguration(proxyBeanMethods = false)
    @Import(WithoutLoanProofs::class)
    class TestProviders {
        @Bean
        fun sweepSavingsProvider(dsl: DSLContext) = SweepSavingsProvider(dsl)
    }

    @BeforeEach
    fun resetProvider() {
        savings.reset()
    }

    @Test
    fun `a built projection is reconciled by the system and the evidence names its source`() {
        val tenant = provisionTenant("sweep-sound")
        post(tenant, "dep-1", "1000.00")
        rollover.settleDay(tenant.organisationId, tenant.businessDate)
        savings.balance = BigDecimal("-1000.00")

        val result = scheduledProof.prove(candidate(tenant))

        assertEquals(ScheduledProofOutcome.MATCHED, result.outcome)
        assertFalse(result.projectionNotBuilt, "a built projection was proven")
        val run = onlyRun(tenant)
        assertEquals(ReconciliationStatus.MATCHED, run.status)
        assertEquals(SystemActor.ID, run.runBy)
        assertNull(run.branchId, "a scheduled proof is tenant-wide")
        assertEquals(tenant.businessDate, run.asOf)
        // The configured tolerance is named even where equality made it unnecessary, and the row
        // says which day of the derived projection the ledger side leaned on.
        assertEquals("CONFIGURED", run.detail["toleranceSource"])
        assertEquals(tenant.businessDate.toString(), run.detail["glProjectionWatermark"])
        assertNotNull(run.detail["glCheckpointDate"])
        assertEquals(0, auditRows(tenant, "reconciliation.tolerance_match").size)
    }

    @Test
    fun `a tenant whose projection was never built is reconciled from the journal alone`() {
        val tenant = provisionTenant("sweep-unbuilt")
        post(tenant, "dep-1", "1000.00")
        savings.balance = BigDecimal("-1000.00")

        val result = scheduledProof.prove(candidate(tenant))

        // Nothing is projected, so there is nothing for the drift proof to call missing, and the
        // result says so rather than looking like a projection that was checked (#392).
        assertEquals(ScheduledProofOutcome.MATCHED, result.outcome)
        assertTrue(result.projectionNotBuilt)
        val run = onlyRun(tenant)
        assertNotNull(run.detail["glCheckpointDate"])
        assertNull(run.detail["glProjectionWatermark"], "no projection, so no watermark to name")
    }

    @Test
    fun `a break is recorded by the system, and a person other than it can resolve it`() {
        val tenant = provisionTenant("sweep-break")
        post(tenant, "dep-1", "1000.00")
        rollover.settleDay(tenant.organisationId, tenant.businessDate)
        savings.balance = BigDecimal("-950.00")
        val breaksBefore = scheduledRuns("break")

        val result = scheduledProof.prove(candidate(tenant))

        // SEC-01: the configured tolerance is 0.60, so a 50.00 break stays a break.
        assertEquals(ScheduledProofOutcome.BREAK, result.outcome)
        val run = onlyRun(tenant)
        assertEquals(ReconciliationStatus.BREAK, run.status)
        assertEquals(breaksBefore + 1, scheduledRuns("break"), "the system's break is counted")
        assertEquals(0, auditRows(tenant, "reconciliation.tolerance_match").size)
        val resolved =
            withRequestContext {
                reconciliation.resolve(
                    ResolveReconciliationCommand(
                        tenant.organisationId,
                        tenant.checker,
                        run.id,
                        "Timing: deposit posted after the sub-ledger cut-off",
                    ),
                )
            }
        assertEquals(ReconciliationStatus.RESOLVED, resolved.status)
    }

    @Test
    fun `a difference inside the configured tolerance is accepted, audited and counted`() {
        val tenant = provisionTenant("sweep-tolerance")
        post(tenant, "dep-1", "1000.00")
        rollover.settleDay(tenant.organisationId, tenant.businessDate)
        savings.balance = BigDecimal("-999.50")

        val result = scheduledProof.prove(candidate(tenant))

        assertEquals(ScheduledProofOutcome.TOLERANCE_MATCHED, result.outcome)
        val run = onlyRun(tenant)
        assertEquals(ReconciliationStatus.MATCHED, run.status)
        assertEquals(BigDecimal("0.600000"), run.tolerance)
        val audit = auditRows(tenant, "reconciliation.tolerance_match").single()
        assertEquals("SYSTEM", audit.actorType)
        assertEquals("HIGH", audit.severity)
        assertEquals(run.id, audit.resourceId)
        assertEquals(
            setOf("accountId", "asOfDate", "toleranceSource"),
            audit.metadataKeys,
            "the audit row carries neither amount",
        )
        AccountingAuditScan.assertCarriesNoFreeText(dsl, tenant.organisationId, "999.5")
        // The readiness count flags a latest run that passed only on a tolerance.
        assertEquals(1L, readiness.snapshot(tenant.organisationId).latestToleranceMatchedRuns)
        assertEquals(0L, readiness.snapshot(tenant.organisationId).latestBreakRuns)
    }

    @Test
    fun `a corrupted projection row withholds the reconciliation and is counted`() {
        val tenant = provisionTenant("sweep-drift")
        post(tenant, "dep-1", "1000.00")
        rollover.settleDay(tenant.organisationId, tenant.businessDate)
        savings.balance = BigDecimal("-1000.00")
        dsl
            .update(GL_ACCOUNT_DAILY_BALANCE)
            .set(GL_ACCOUNT_DAILY_BALANCE.CREDIT_FUNCTIONAL, BigDecimal("999.000000"))
            // A control account is functional, so its two sets of figures are one set (V51).
            .set(GL_ACCOUNT_DAILY_BALANCE.CREDIT_ACCOUNT_CURRENCY, BigDecimal("999.000000"))
            .where(GL_ACCOUNT_DAILY_BALANCE.ORGANISATION_ID.eq(tenant.organisationId))
            .and(GL_ACCOUNT_DAILY_BALANCE.GL_ACCOUNT_ID.eq(tenant.controlAccountId))
            .execute()

        val result = scheduledProof.prove(candidate(tenant))

        // A MATCHED or BREAK read from a balance the journal contradicts would be wrong evidence.
        assertEquals(ScheduledProofOutcome.PROJECTION_UNSOUND, result.outcome)
        assertTrue(result.driftRows >= 1, "the drift is counted: $result")
        assertEquals(0, runRows(tenant).size, "no reconciliation was recorded")
        assertNull(savings.lastQuery, "the sub-ledger was not even asked")
    }

    @Test
    fun `an opening offset is caught by the chain proof the drift proof cannot see`() {
        val tenant = provisionTenant("sweep-chain")
        post(tenant, "dep-1", "1000.00")
        rollover.settleDay(tenant.organisationId, tenant.businessDate)
        dsl
            .update(GL_ACCOUNT_DAILY_BALANCE)
            .set(GL_ACCOUNT_DAILY_BALANCE.OPENING_SIGNED_FUNCTIONAL, BigDecimal("5.000000"))
            .set(GL_ACCOUNT_DAILY_BALANCE.OPENING_SIGNED_ACCOUNT_CURRENCY, BigDecimal("5.000000"))
            .where(GL_ACCOUNT_DAILY_BALANCE.ORGANISATION_ID.eq(tenant.organisationId))
            .and(GL_ACCOUNT_DAILY_BALANCE.GL_ACCOUNT_ID.eq(tenant.controlAccountId))
            .execute()

        val result = scheduledProof.prove(candidate(tenant))

        assertEquals(ScheduledProofOutcome.PROJECTION_UNSOUND, result.outcome)
        assertEquals(0, result.driftRows, "every day's debit, credit and count is right")
        assertTrue(result.openingChainBreaks >= 1, "$result")
        assertEquals(0, runRows(tenant).size)
    }

    @Test
    fun `a control class with no provider is counted, not failed`() {
        val tenant = provisionTenant("sweep-no-provider")
        val loans =
            schema.insertControlAccount(
                tenant.organisationId,
                "1300",
                "ASSET",
                ControlSubledgerKind.LOAN_PRINCIPAL,
            )

        val result =
            scheduledProof.prove(
                SweepCandidate(tenant.organisationId, loans, ControlSubledgerKind.LOAN_PRINCIPAL),
            )

        assertEquals(ScheduledProofOutcome.NO_PROVIDER, result.outcome)
        assertEquals(0, runRows(tenant).size)
    }

    @Test
    fun `an organisation with no business date is not eligible`() {
        val tenant = provisionTenant("sweep-no-date")
        dsl
            .deleteFrom(BUSINESS_DATE)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(tenant.organisationId))
            .execute()

        assertEquals(
            ScheduledProofOutcome.NOT_ELIGIBLE,
            scheduledProof.prove(candidate(tenant)).outcome,
        )
    }

    @Test
    fun `the proof reads one snapshot and a posting is neither blocked by it nor seen`() {
        val tenant = provisionTenant("sweep-snapshot")
        post(tenant, "dep-1", "1000.00")
        rollover.settleDay(tenant.organisationId, tenant.businessDate)
        savings.mirrorsAccount = tenant.controlAccountId
        // A posting that commits while the proof is open, from another connection. Were the proof
        // holding a lock the posting path needs, this would time out; were it reading the newest
        // state, the two balances would differ and the run would be a BREAK.
        savings.duringAggregate = { postFromAnotherThread(tenant, "dep-straddle", "500.00") }

        val result = scheduledProof.prove(candidate(tenant))

        assertEquals("repeatable read", savings.observedIsolation)
        assertEquals(ScheduledProofOutcome.MATCHED, result.outcome)
        assertEquals(BigDecimal("-1000.000000"), onlyRun(tenant).glBalance)
        assertEquals(
            2,
            dsl
                .selectCount()
                .from(JOURNAL_LINE)
                .where(JOURNAL_LINE.ORGANISATION_ID.eq(tenant.organisationId))
                .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(tenant.controlAccountId))
                .fetchSingle(0, Int::class.java),
            "the interleaved posting is real, committed and belongs to the next proof",
        )
    }

    @Test
    fun `a maker cannot clear a break from readiness by proving another branch`() {
        val tenant = provisionTenant("sweep-scope-mask")
        post(tenant, "dep-1", "1000.00")
        val emptyBranch = schema.insertBranch(tenant.organisationId, "B2")
        savings.balance = BigDecimal("-950.00")
        val broken = withRequestContext { reconciliation.run(runCommand(tenant)) }
        assertEquals(ReconciliationStatus.BREAK, broken.status)
        assertEquals(1L, readiness.snapshot(tenant.organisationId).latestBreakRuns)

        // RUL-12, the bypass: the maker proves a branch the break is not in, for the same date.
        // Both sides are zero there, so the run is MATCHED and is the newest run of the account.
        savings.balance = BigDecimal.ZERO
        val masking =
            withRequestContext { reconciliation.run(runCommand(tenant, branchId = emptyBranch)) }
        assertEquals(ReconciliationStatus.MATCHED, masking.status)

        assertEquals(
            1L,
            readiness.snapshot(tenant.organisationId).latestBreakRuns,
            "a run that proved another scope must not clear the break from close-of-business",
        )
        // Only a person holding reconciliation.resolve, or a later proof of the same scope that
        // matches, takes it out of the count.
        savings.balance = BigDecimal("-1000.00")
        withRequestContext { reconciliation.run(runCommand(tenant)) }
        assertEquals(0L, readiness.snapshot(tenant.organisationId).latestBreakRuns)
    }

    @Test
    fun `the store's window order is stable and bounded, and a new account joins last`() {
        val first = provisionTenant("sweep-store-a")
        val second = provisionTenant("sweep-store-b")
        schema.insertControlAccount(
            second.organisationId,
            "3100",
            "EQUITY",
            ControlSubledgerKind.SHARE_CAPITAL,
        )

        val total = sweepStore.countControlAccounts()
        val all = sweepStore.controlAccounts(total, 0)

        assertEquals(total, all.size)
        assertTrue(all.any { it.accountId == first.controlAccountId })
        assertEquals(all, sweepStore.controlAccounts(total, 0), "the order is total and stable")
        // A window of one, at each offset, is that element of the list: the rotation walks it.
        all.forEachIndexed { index, candidate ->
            assertEquals(candidate, sweepStore.controlAccounts(1, index).single())
        }
        assertEquals(emptyList(), sweepStore.controlAccounts(5, total))

        // #392: a control account added to a tenant that sorts before others (the first one
        // provisioned here) joins the end, so no account already listed changes position and the
        // day's window offset still points where it did. In tenant order it landed before the
        // second tenant's accounts and pushed each of them one place back.
        val added =
            schema.insertControlAccount(
                first.organisationId,
                "1300",
                "ASSET",
                ControlSubledgerKind.LOAN_PRINCIPAL,
            )
        val after = sweepStore.controlAccounts(total + 1, 0)
        assertEquals(all, after.take(total), "no account already enumerated may move")
        assertEquals(added, after.last().accountId)
    }

    @Test
    fun `a whole sweep proves every tenant's control accounts and its counts add up`() {
        val tenant = provisionTenant("sweep-whole")
        post(tenant, "dep-1", "1000.00")
        rollover.settleDay(tenant.organisationId, tenant.businessDate)
        savings.balance = BigDecimal("-1000.00")

        val run = sweep.run()

        assertTrue(run.controlAccounts >= 1)
        assertEquals(
            run.controlAccounts,
            run.matched + run.toleranceMatched + run.breaks + run.projectionUnsound +
                run.noProvider + run.notEligible + run.failed,
        )
        assertEquals(0, run.failed, "no account's proof may have thrown: $run")
        assertEquals(ReconciliationStatus.MATCHED, onlyRun(tenant).status)
        // The gauges hold the run that was just returned, not the sum of any earlier run.
        assertEquals(
            run.controlAccounts.toDouble(),
            meters
                .get("finaxis.accounting.proof_sweep.findings")
                .tags("kind", "control_accounts")
                .gauge()
                .value(),
        )
        assertEquals(
            run.journalOrganisations.toDouble(),
            meters
                .get("finaxis.accounting.proof_sweep.findings")
                .tags("kind", "journal_organisations")
                .gauge()
                .value(),
        )
    }

    @Test
    fun `a foreign account's projection is proven, caught when its own-currency figures drift`() {
        val tenant = provisionTenant("sweep-foreign")
        val usd = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        postForeign(tenant, usd, "fx-1")
        rollover.settleDay(tenant.organisationId, tenant.businessDate)
        val candidate = ForeignSweepCandidate(tenant.organisationId, usd)

        val sound = scheduledProof.proveProjection(candidate)

        assertEquals(ForeignProofOutcome.SOUND, sound.outcome, "$sound")
        dsl
            .update(GL_ACCOUNT_DAILY_BALANCE)
            .set(GL_ACCOUNT_DAILY_BALANCE.DEBIT_ACCOUNT_CURRENCY, BigDecimal("999.000000"))
            .where(GL_ACCOUNT_DAILY_BALANCE.ORGANISATION_ID.eq(tenant.organisationId))
            .and(GL_ACCOUNT_DAILY_BALANCE.GL_ACCOUNT_ID.eq(usd))
            .execute()

        val unsound = scheduledProof.proveProjection(candidate)

        assertEquals(ForeignProofOutcome.UNSOUND, unsound.outcome, "$unsound")
        assertTrue(unsound.driftRows >= 1, "$unsound")
        assertEquals(0, runRows(tenant).size, "a foreign account is never reconciled")
    }

    @Test
    fun `the foreign window lists only live foreign accounts, in a stable order`() {
        val tenant = provisionTenant("sweep-foreign-window")
        val usd = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")

        val all = sweepStore.foreignAccounts(Int.MAX_VALUE, 0)

        assertTrue(all.any { it.accountId == usd && it.organisationId == tenant.organisationId })
        assertFalse(all.any { it.accountId == tenant.cashAccountId }, "KES is functional")
        assertEquals(all.map { it.accountId }, all.map { it.accountId }.sorted())
        assertEquals(all.size, sweepStore.countForeignAccounts())
    }

    @Test
    fun `a whole sweep counts foreign accounts apart from control accounts`() {
        val tenant = provisionTenant("sweep-whole-foreign")
        val usd = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        postForeign(tenant, usd, "fx-2")
        rollover.settleDay(tenant.organisationId, tenant.businessDate)

        val run = sweep.run()

        assertTrue(run.foreignAccounts >= 1, "$run")
        assertEquals(
            run.foreignAccounts,
            run.foreignProjectionSound + run.foreignProjectionUnsound + run.foreignNotEligible +
                run.foreignProofsFailed,
        )
        assertEquals(0, run.foreignProofsFailed, "$run")
    }

    // ---- helpers ------------------------------------------------------------------------------

    /** The scheduled reconciliation runs of [status], as the meter counts them. */
    private fun scheduledRuns(status: String): Double =
        meters
            .find("finaxis.accounting.reconciliation.runs")
            .tags("trigger", "scheduled", "status", status)
            .counter()
            ?.count() ?: 0.0

    /** The stand-in for a product module's subsidiary ledger, as in the reconciliation suite. */
    class SweepSavingsProvider(
        private val dsl: DSLContext,
    ) : SubledgerProofProvider {
        var balance: BigDecimal = BigDecimal.ZERO

        var lastQuery: SubledgerProofQuery? = null
            private set

        var observedIsolation: String? = null
            private set

        var duringAggregate: (() -> Unit)? = null

        var mirrorsAccount: UUID? = null

        override val providerName = "savings-sweep-fake"

        // Lending's class: ownership is exclusive, so [WithoutLoanProofs] makes room.
        override fun supports(kind: ControlSubledgerKind) =
            kind == ControlSubledgerKind.ACCRUED_INTEREST_RECEIVABLE

        override fun aggregate(query: SubledgerProofQuery): SubledgerAggregate {
            lastQuery = query
            observedIsolation =
                dsl.fetchValue(
                    DSL.field("current_setting('transaction_isolation')", String::class.java),
                )
            duringAggregate?.invoke()
            val account = mirrorsAccount
            return SubledgerAggregate(
                if (account == null) balance else mirrored(query.organisationId, account),
                query.currencyCode,
                positionCount = 1,
            )
        }

        fun reset() {
            balance = BigDecimal.ZERO
            lastQuery = null
            observedIsolation = null
            duringAggregate = null
            mirrorsAccount = null
        }

        private fun mirrored(
            organisationId: UUID,
            accountId: UUID,
        ): BigDecimal =
            dsl
                .select(
                    DSL.coalesce(DSL.sum(JOURNAL_LINE.SIGNED_FUNCTIONAL_AMOUNT), BigDecimal.ZERO),
                ).from(JOURNAL_LINE)
                .where(JOURNAL_LINE.ORGANISATION_ID.eq(organisationId))
                .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(accountId))
                .fetchOne(0, BigDecimal::class.java) ?: BigDecimal.ZERO
    }

    private data class Tenant(
        val organisationId: UUID,
        val branchId: UUID,
        val businessDate: LocalDate,
        val cashAccountId: UUID,
        val controlAccountId: UUID,
        val checker: UUID,
    )

    private data class StoredRun(
        val id: UUID,
        val status: ReconciliationStatus,
        val runBy: UUID?,
        val branchId: UUID?,
        val asOf: LocalDate,
        val glBalance: BigDecimal,
        val tolerance: BigDecimal,
        val detail: Map<String, Any?>,
    )

    private data class StoredAudit(
        val actorType: String,
        val severity: String,
        val resourceId: UUID?,
        val metadataKeys: Set<String>,
    )

    private fun runCommand(
        tenant: Tenant,
        branchId: UUID? = null,
    ) = RunReconciliationCommand(
        organisationId = tenant.organisationId,
        actorId = MAKER,
        accountId = tenant.controlAccountId,
        asOfDate = tenant.businessDate,
        branchId = branchId,
    )

    private fun candidate(tenant: Tenant) =
        SweepCandidate(
            tenant.organisationId,
            tenant.controlAccountId,
            ControlSubledgerKind.ACCRUED_INTEREST_RECEIVABLE,
        )

    private fun runRows(tenant: Tenant): List<StoredRun> =
        dsl
            .selectFrom(CONTROL_ACCOUNT_RECONCILIATION_RUN)
            .where(CONTROL_ACCOUNT_RECONCILIATION_RUN.ORGANISATION_ID.eq(tenant.organisationId))
            .orderBy(CONTROL_ACCOUNT_RECONCILIATION_RUN.ID)
            .fetch()
            .map {
                StoredRun(
                    id = it.id!!,
                    status = ReconciliationStatus.valueOf(it.status!!),
                    runBy = it.createdBy,
                    branchId = it.branchId,
                    asOf = it.asOfDate!!,
                    glBalance = it.glBalance!!,
                    tolerance = it.tolerance!!,
                    detail =
                        json.readValue(
                            it.subledgerDetailJsonb!!.data(),
                            object : TypeReference<Map<String, Any?>>() {},
                        ),
                )
            }

    private fun onlyRun(tenant: Tenant): StoredRun = runRows(tenant).single()

    private fun auditRows(
        tenant: Tenant,
        action: String,
    ): List<StoredAudit> =
        dsl
            .selectFrom(AUDIT_EVENT)
            .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.organisationId))
            .and(AUDIT_EVENT.ACTION.eq(action))
            .fetch()
            .map {
                StoredAudit(
                    actorType = it.actorType!!,
                    severity = it.severity!!,
                    resourceId = it.entityId,
                    metadataKeys =
                        json
                            .readTree(it.metadataJsonb!!.data())
                            .fieldNames()
                            .asSequence()
                            .toSet(),
                )
            }

    private fun provisionTenant(label: String): Tenant {
        val organisationId = tenants.createActiveOrganisation(label, MAKER)
        val checker = newChecker("$label-${UUID.randomUUID()}")
        tenants.grantTenantAdmin(organisationId, checker)
        ViewCoupledGrants.grantDirectly(
            dsl,
            organisationId,
            checker,
            AccountingPermissions.RECONCILIATION_RESOLVE,
        )
        val businessDate =
            requireNotNull(
                dsl
                    .select(BUSINESS_DATE.CURRENT_BUSINESS_DATE)
                    .from(BUSINESS_DATE)
                    .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisationId))
                    .fetchOne(BUSINESS_DATE.CURRENT_BUSINESS_DATE),
            )
        val branchId =
            requireNotNull(
                dsl
                    .select(BRANCH.ID)
                    .from(BRANCH)
                    .where(BRANCH.ORGANISATION_ID.eq(organisationId))
                    .and(BRANCH.BRANCH_CODE.eq("HEAD_OFFICE"))
                    .fetchOne(BRANCH.ID),
            )
        openPeriodCovering(organisationId, businessDate)
        return Tenant(
            organisationId = organisationId,
            branchId = branchId,
            businessDate = businessDate,
            cashAccountId = schema.insertAccount(organisationId, "1010", "ASSET"),
            controlAccountId =
                schema.insertControlAccount(
                    organisationId,
                    "2100",
                    "LIABILITY",
                    ControlSubledgerKind.ACCRUED_INTEREST_RECEIVABLE,
                ),
            checker = checker,
        )
    }

    private fun openPeriodCovering(
        organisationId: UUID,
        date: LocalDate,
    ) {
        val now = OffsetDateTime.now()
        val yearId =
            dsl
                .insertInto(ACCOUNTING_FISCAL_YEAR)
                .set(ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID, organisationId)
                .set(ACCOUNTING_FISCAL_YEAR.YEAR_CODE, "FY${date.year}")
                .set(ACCOUNTING_FISCAL_YEAR.YEAR_NAME, "Financial year ${date.year}")
                .set(ACCOUNTING_FISCAL_YEAR.START_DATE, date.withDayOfYear(1))
                .set(ACCOUNTING_FISCAL_YEAR.END_DATE, date.withDayOfYear(date.lengthOfYear()))
                .set(ACCOUNTING_FISCAL_YEAR.CREATED_AT, now)
                .set(ACCOUNTING_FISCAL_YEAR.UPDATED_AT, now)
                .returning(ACCOUNTING_FISCAL_YEAR.ID)
                .fetchOne()!!
                .id!!
        dsl
            .insertInto(ACCOUNTING_FISCAL_PERIOD)
            .set(ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID, organisationId)
            .set(ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID, yearId)
            .set(ACCOUNTING_FISCAL_PERIOD.PERIOD_NUMBER, date.monthValue)
            .set(ACCOUNTING_FISCAL_PERIOD.PERIOD_NAME, "Period ${date.monthValue}")
            .set(ACCOUNTING_FISCAL_PERIOD.START_DATE, date.withDayOfMonth(1))
            .set(ACCOUNTING_FISCAL_PERIOD.END_DATE, date.withDayOfMonth(date.lengthOfMonth()))
            .set(ACCOUNTING_FISCAL_PERIOD.STATUS, "OPEN")
            .set(ACCOUNTING_FISCAL_PERIOD.CREATED_AT, now)
            .set(ACCOUNTING_FISCAL_PERIOD.UPDATED_AT, now)
            .execute()
    }

    /** A deposit: cash debited, the savings control account credited, through the engine. */
    private fun post(
        tenant: Tenant,
        reference: String,
        amount: String,
    ) = RequestContexts.with(
        RequestContext(
            tenant = TenantContext(tenant.organisationId),
            branch = BranchContext(tenant.branchId),
            actor = ActorContext(MAKER, null, null, null),
        ),
    ) {
        withRequestContext {
            postings.execute("Posting a sweep scenario's deposit") {
                engine.post(
                    LedgerPostingRequest(
                        context = AccountingContext(tenant.organisationId, tenant.branchId, MAKER),
                        source =
                            AccountingSourceReference(
                                "savings",
                                "SAVINGS_DEPOSIT",
                                uuidV7(),
                                reference,
                            ),
                        eventCode = "SAVINGS_DEPOSIT",
                        entryType = JournalEntryType.STANDARD,
                    ),
                ) {
                    ResolvedLegs(
                        listOf(
                            PostingLeg(tenant.cashAccountId, PostingSide.DEBIT, kes(amount)),
                            PostingLeg(
                                tenant.controlAccountId,
                                PostingSide.CREDIT,
                                kes(amount),
                                subledgerReference = "SAV-0001",
                            ),
                        ),
                        null,
                    )
                }
            }
        }
    }

    /** A USD asset leg of 100 at 129.5 against cash, through the engine. */
    private fun postForeign(
        tenant: Tenant,
        usd: UUID,
        reference: String,
    ) = RequestContexts.with(
        RequestContext(
            tenant = TenantContext(tenant.organisationId),
            branch = BranchContext(tenant.branchId),
            actor = ActorContext(MAKER, null, null, null),
        ),
    ) {
        withRequestContext {
            postings.execute("Posting a sweep scenario's foreign leg") {
                engine.post(
                    LedgerPostingRequest(
                        context = AccountingContext(tenant.organisationId, tenant.branchId, MAKER),
                        source =
                            AccountingSourceReference(
                                "savings",
                                "SAVINGS_DEPOSIT",
                                uuidV7(),
                                reference,
                            ),
                        eventCode = "SAVINGS_DEPOSIT",
                        entryType = JournalEntryType.STANDARD,
                    ),
                ) {
                    ResolvedLegs(
                        listOf(
                            PostingLeg(
                                usd,
                                PostingSide.DEBIT,
                                MonetaryAmount(BigDecimal("100.00"), "USD"),
                                functionalPerUnitRate = BigDecimal("129.5"),
                                functionalAmount = BigDecimal("12950.00"),
                            ),
                            PostingLeg(tenant.cashAccountId, PostingSide.CREDIT, kes("12950.00")),
                        ),
                        null,
                    )
                }
            }
        }
    }

    /** Committed by another thread while the caller's transaction stays open. */
    private fun postFromAnotherThread(
        tenant: Tenant,
        reference: String,
        amount: String,
    ) = Executors.newVirtualThreadPerTaskExecutor().use { executor ->
        executor
            .submit { post(tenant, reference, amount) }
            .get(INTERLEAVED_POST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }

    private fun kes(amount: String) = MonetaryAmount(BigDecimal(amount), "KES")

    private fun newChecker(label: String): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.USERNAME, "sweep.checker.$label")
            .set(USER_ACCOUNT.EMAIL, "sweep.checker.$label@finaxis.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, "Sweep Checker")
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .returning(USER_ACCOUNT.ID)
            .fetchOne()!!
            .id!!
    }

    private companion object {
        val MAKER: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")

        /** A hang here is a lock cycle, so it is a bound that fails rather than a stuck build. */
        const val INTERLEAVED_POST_TIMEOUT_SECONDS = 30L
    }
}
