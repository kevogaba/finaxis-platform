package com.finaxis.platform.accounting.application.reconciliation

import com.finaxis.platform.accounting.AccountingBusinessDate
import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerAggregate
import com.finaxis.platform.accounting.SubledgerProofProvider
import com.finaxis.platform.accounting.SubledgerProofQuery
import com.finaxis.platform.accounting.application.balances.BalanceKey
import com.finaxis.platform.accounting.application.balances.DailyBalanceProjectionService
import com.finaxis.platform.accounting.application.balances.OpeningChainBreak
import com.finaxis.platform.accounting.application.balances.ProjectionDrift
import com.finaxis.platform.accounting.application.balances.ProjectionProof
import com.finaxis.platform.accounting.config.AccountingProofSweepProperties
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * One account's scheduled proof, decision by decision (#362), with the two services it drives
 * mocked so that what it asks of them is what is asserted.
 *
 * The decision that matters most is the order: the projection proofs run first, and an unsound
 * projection means **no reconciliation is recorded**, because evidence read from a balance known to
 * disagree with the journal would be wrong rather than absent.
 */
class ControlAccountScheduledProofTests {
    private val projection = mock<DailyBalanceProjectionService>()
    private val reconciliation = mock<ControlAccountReconciliationService>()
    private val tenants = TenantLookup()
    private val businessDates = BusinessDateLookup()
    private val provider = OwnerOf(ControlSubledgerKind.SAVINGS_DEPOSITS)

    @Test
    fun `an organisation that cannot transact, or has no business date, is not eligible`() {
        tenants.postable = false
        assertEquals(ScheduledProofOutcome.NOT_ELIGIBLE, proof().prove(candidate()).outcome)

        tenants.postable = true
        businessDates.current = null
        assertEquals(ScheduledProofOutcome.NOT_ELIGIBLE, proof().prove(candidate()).outcome)

        verify(projection, never()).proveAsSystem(any(), any(), any(), any())
        verify(reconciliation, never()).runAsSystem(any(), any(), any())
    }

    @Test
    fun `the projection is proved over the window that ends on the business date`() {
        soundProjection()
        matchedRun(difference = "0")

        proof(AccountingProofSweepProperties(windowDays = 31)).prove(candidate())

        verify(projection).proveAsSystem(ORGANISATION, ACCOUNT, TODAY.minusDays(30), TODAY)
        verify(reconciliation).runAsSystem(ORGANISATION, ACCOUNT, TODAY)
    }

    @Test
    fun `a window of one day proves only the business date`() {
        soundProjection()
        matchedRun(difference = "0")

        proof(AccountingProofSweepProperties(windowDays = 1)).prove(candidate())

        verify(projection).proveAsSystem(ORGANISATION, ACCOUNT, TODAY, TODAY)
    }

    @Test
    fun `an unsound projection is reported with its counts and records no reconciliation`() {
        whenever(projection.proveAsSystem(ORGANISATION, ACCOUNT, TODAY.minusDays(30), TODAY))
            .thenReturn(
                ProjectionProof(
                    drift = List(3) { drift(it) },
                    openingChainBreaks = listOf(chainBreak()),
                ),
            )

        val result = proof().prove(candidate())

        assertEquals(ScheduledProofOutcome.PROJECTION_UNSOUND, result.outcome)
        assertEquals(3, result.driftRows)
        assertEquals(1, result.openingChainBreaks)
        verify(reconciliation, never()).runAsSystem(any(), any(), any())
    }

    @Test
    fun `an opening-chain break alone is enough to withhold the reconciliation`() {
        whenever(projection.proveAsSystem(ORGANISATION, ACCOUNT, TODAY.minusDays(30), TODAY))
            .thenReturn(ProjectionProof(emptyList(), listOf(chainBreak())))

        assertEquals(ScheduledProofOutcome.PROJECTION_UNSOUND, proof().prove(candidate()).outcome)
        verify(reconciliation, never()).runAsSystem(any(), any(), any())
    }

    @Test
    fun `a class no module answers for is counted, after its projection was proved`() {
        soundProjection()

        val result = proof(providers = emptyList()).prove(candidate())

        assertEquals(ScheduledProofOutcome.NO_PROVIDER, result.outcome)
        verify(projection).proveAsSystem(ORGANISATION, ACCOUNT, TODAY.minusDays(30), TODAY)
        verify(reconciliation, never()).runAsSystem(any(), any(), any())
    }

    @Test
    fun `a projection never built is carried on the result, whatever the outcome`() {
        whenever(projection.proveAsSystem(ORGANISATION, ACCOUNT, TODAY.minusDays(30), TODAY))
            .thenReturn(ProjectionProof(emptyList(), emptyList(), projectionNotBuilt = true))
        matchedRun(difference = "0")

        val reconciled = proof().prove(candidate())
        val unanswered = proof(providers = emptyList()).prove(candidate())

        assertEquals(ScheduledProofOutcome.MATCHED, reconciled.outcome)
        assertTrue(reconciled.projectionNotBuilt)
        assertEquals(ScheduledProofOutcome.NO_PROVIDER, unanswered.outcome)
        assertTrue(unanswered.projectionNotBuilt)

        soundProjection()
        assertFalse(proof().prove(candidate()).projectionNotBuilt, "a built one is not flagged")
    }

    @Test
    fun `the reconciliation's verdict becomes the outcome`() {
        soundProjection()

        matchedRun(difference = "0")
        assertEquals(ScheduledProofOutcome.MATCHED, proof().prove(candidate()).outcome)

        matchedRun(difference = "0.5")
        assertEquals(ScheduledProofOutcome.TOLERANCE_MATCHED, proof().prove(candidate()).outcome)

        whenever(reconciliation.runAsSystem(ORGANISATION, ACCOUNT, TODAY))
            .thenReturn(run(ReconciliationStatus.BREAK, "50"))
        assertEquals(ScheduledProofOutcome.BREAK, proof().prove(candidate()).outcome)
    }

    @Test
    fun `the owner's wrong positions are carried whatever the reconciliation finds`() {
        soundProjection()
        matchedRun(difference = "0")
        assertEquals(0, proof().prove(candidate()).positionViolations)

        provider.violations = 2
        val proved = proof().prove(candidate())

        assertEquals(ScheduledProofOutcome.MATCHED, proved.outcome)
        assertEquals(2, proved.positionViolations)
    }

    @Test
    fun `a foreign account's projection is proved over the window and never reconciled`() {
        soundProjection()

        val result = proof().proveProjection(foreign())

        assertEquals(ForeignProofOutcome.SOUND, result.outcome)
        verify(projection).proveAsSystem(ORGANISATION, ACCOUNT, TODAY.minusDays(30), TODAY)
        verify(reconciliation, never()).runAsSystem(any(), any(), any())
    }

    @Test
    fun `an unsound foreign projection carries its counts, and one never built is flagged`() {
        whenever(projection.proveAsSystem(ORGANISATION, ACCOUNT, TODAY.minusDays(30), TODAY))
            .thenReturn(
                ProjectionProof(List(2) { drift(it) }, listOf(chainBreak())),
                ProjectionProof(emptyList(), emptyList(), projectionNotBuilt = true),
            )

        val unsound = proof().proveProjection(foreign())
        val notBuilt = proof().proveProjection(foreign())

        assertEquals(ForeignProofOutcome.UNSOUND, unsound.outcome)
        assertEquals(2, unsound.driftRows)
        assertEquals(1, unsound.openingChainBreaks)
        assertEquals(ForeignProofOutcome.SOUND, notBuilt.outcome)
        assertTrue(notBuilt.projectionNotBuilt)
        verify(reconciliation, never()).runAsSystem(any(), any(), any())
    }

    @Test
    fun `a foreign account of a tenant that cannot transact is not eligible and not proved`() {
        tenants.postable = false

        assertEquals(
            ForeignProofOutcome.NOT_ELIGIBLE,
            proof().proveProjection(foreign()).outcome,
        )
        verify(projection, never()).proveAsSystem(any(), any(), any(), any())
    }

    private fun foreign() = ForeignSweepCandidate(ORGANISATION, ACCOUNT)

    private fun soundProjection() {
        whenever(projection.proveAsSystem(ORGANISATION, ACCOUNT, TODAY.minusDays(30), TODAY))
            .thenReturn(ProjectionProof(emptyList(), emptyList()))
        whenever(projection.proveAsSystem(ORGANISATION, ACCOUNT, TODAY, TODAY))
            .thenReturn(ProjectionProof(emptyList(), emptyList()))
    }

    private fun matchedRun(difference: String) {
        whenever(reconciliation.runAsSystem(ORGANISATION, ACCOUNT, TODAY))
            .thenReturn(run(ReconciliationStatus.MATCHED, difference))
    }

    private fun proof(
        properties: AccountingProofSweepProperties = AccountingProofSweepProperties(),
        providers: List<SubledgerProofProvider> = listOf(provider),
    ) = ControlAccountScheduledProof(
        projection,
        reconciliation,
        SubledgerProofProviderRegistry(providers),
        tenants,
        businessDates,
        properties,
    )

    private fun candidate() =
        SweepCandidate(ORGANISATION, ACCOUNT, ControlSubledgerKind.SAVINGS_DEPOSITS)

    private fun drift(day: Int) =
        ProjectionDrift(
            key = BalanceKey(ORGANISATION, ACCOUNT, null, "KES"),
            postingDate = TODAY.minusDays(day.toLong()),
            projectedDebit = null,
            projectedCredit = null,
            projectedLineCount = null,
            journalDebit = BigDecimal.TEN,
            journalCredit = BigDecimal.ZERO,
            journalLineCount = 1,
        )

    private fun chainBreak() =
        OpeningChainBreak(
            BalanceKey(ORGANISATION, ACCOUNT, null, "KES"),
            TODAY,
            BigDecimal.ONE,
            BigDecimal.ZERO,
        )

    private fun run(
        status: ReconciliationStatus,
        difference: String,
    ) = ReconciliationRun(
        id = UUID(2, 1),
        organisationId = ORGANISATION,
        accountId = ACCOUNT,
        branchId = null,
        kind = ControlSubledgerKind.SAVINGS_DEPOSITS,
        asOfDate = TODAY,
        currencyCode = "KES",
        glBalance = BigDecimal(difference),
        subledgerBalance = BigDecimal.ZERO,
        difference = BigDecimal(difference),
        tolerance = BigDecimal.ONE,
        status = status,
        provider = "savings",
        detail = emptyMap(),
        resolutionReason = null,
        resolvedBy = null,
        resolvedAt = null,
        runBy = null,
        runAt = Instant.EPOCH,
    )

    private class TenantLookup : AccountingTenantLookup {
        override fun branchIdsByCode(
            organisationId: UUID,
            codes: Set<String>,
        ): Map<String, UUID> = emptyMap()

        var postable = true

        override fun isOrganisationPostable(organisationId: UUID) = postable

        override fun isBranchPostable(
            organisationId: UUID,
            branchId: UUID,
        ) = error("not used")

        override fun isBranchPostableForPosting(
            organisationId: UUID,
            branchId: UUID,
        ) = error("not used")

        override fun branchBelongsTo(
            organisationId: UUID,
            branchId: UUID,
        ) = error("not used")

        override fun functionalCurrencyOf(organisationId: UUID) = error("not used")

        override fun functionalCurrencyForPosting(organisationId: UUID) = error("not used")
    }

    private class BusinessDateLookup : AccountingBusinessDateLookup {
        var current: AccountingBusinessDate? =
            AccountingBusinessDate(ORGANISATION, TODAY, postingAllowed = true)

        override fun currentBusinessDate(organisationId: UUID) = current

        override fun currentBusinessDateForPosting(organisationId: UUID) = error("not used")
    }

    private class OwnerOf(
        private val kind: ControlSubledgerKind,
    ) : SubledgerProofProvider {
        override val providerName = "savings"

        override fun supports(kind: ControlSubledgerKind) = kind == this.kind

        var violations = 0

        override fun aggregate(query: SubledgerProofQuery): SubledgerAggregate? = error("not used")

        override fun positionViolations(organisationId: UUID) = violations
    }

    private companion object {
        val ORGANISATION: UUID = UUID(0, 1)
        val ACCOUNT: UUID = UUID(1, 1)
        val TODAY: LocalDate = LocalDate.of(2026, 8, 31)
    }
}
