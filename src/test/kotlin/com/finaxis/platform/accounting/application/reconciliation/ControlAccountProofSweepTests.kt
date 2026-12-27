package com.finaxis.platform.accounting.application.reconciliation

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.ProofSweepRun
import com.finaxis.platform.accounting.application.balances.ProjectionFreshness
import com.finaxis.platform.accounting.application.balances.ProjectionFreshnessProof
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.watch.BalanceWatchSweep
import com.finaxis.platform.accounting.application.watch.BalanceWatchTally
import com.finaxis.platform.accounting.config.AccountingProofSweepProperties
import com.finaxis.platform.common.application.ConflictException
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The sweep's bound, its isolation between accounts and its counts (#362), with fakes.
 *
 * What one account's proof does is [ControlAccountScheduledProofTests]'. This is what the sweep
 * adds around it: it takes a bounded window and a different one each day, one account's failure
 * stops no other, and what it returns is a set of counts that adds up.
 */
class ControlAccountProofSweepTests {
    private val store = FakeSweepStore()
    private val proof = mock<ControlAccountScheduledProof>()
    private val journals =
        mock<JournalIntegrityProofSweep> { on { run() } doReturn JournalSweepTally.NONE }
    private val balanceWatch =
        mock<BalanceWatchSweep> { on { run() } doReturn BalanceWatchTally.NONE }
    private val freshness =
        mock<ProjectionFreshnessProof> { on { measure() } doReturn ProjectionFreshness(0, 0, 0) }

    @Test
    fun `a disabled sweep reads nothing and reports nothing`() {
        val sweep = sweepWith(AccountingProofSweepProperties(enabled = false))

        assertEquals(ProofSweepRun.NONE, sweep.run())

        assertTrue(store.windowsRead.isEmpty(), "a disabled sweep must not even enumerate")
        verify(journals, never()).run()
    }

    @Test
    fun `the journal half is reported beside the accounts and an unsound tenant needs attention`() {
        whenever(journals.run()).thenReturn(
            JournalSweepTally(
                organisations = 5,
                sound = 2,
                unsound = 1,
                notEligible = 1,
                failed = 1,
                unsoundJournals = 4,
            ),
        )

        val run = sweepWith().run()

        assertEquals(0, run.controlAccounts, "a tenant needs no control account to be proven")
        assertEquals(5, run.journalOrganisations)
        assertEquals(2, run.journalOrganisationsSound)
        assertEquals(1, run.journalOrganisationsUnsound)
        assertEquals(1, run.journalOrganisationsNotEligible)
        assertEquals(1, run.journalProofsFailed)
        assertEquals(4, run.unsoundJournals)
        assertTrue(run.needsAttention)
    }

    @Test
    fun `an unsound journal alone needs attention, and a tenant with no business date does not`() {
        whenever(journals.run()).thenReturn(JournalSweepTally(1, 0, 1, 0, 0, 1))
        assertTrue(sweepWith().run().needsAttention, "an unbalanced journal is a finding")

        whenever(journals.run()).thenReturn(JournalSweepTally(1, 0, 0, 0, 1, 0))
        assertTrue(sweepWith().run().needsAttention, "a proof that failed proved nothing")

        whenever(journals.run()).thenReturn(JournalSweepTally(2, 1, 0, 1, 0, 0))
        assertFalse(sweepWith().run().needsAttention, "an uninitialised tenant is not a finding")
    }

    @Test
    fun `an inter-branch imbalance is reported and needs attention`() {
        whenever(journals.run()).thenReturn(
            JournalSweepTally(
                1,
                1,
                0,
                0,
                0,
                0,
                interBranchOrganisations = 1,
                interBranchViolations = 2,
            ),
        )

        val run = sweepWith().run()

        assertEquals(1, run.interBranchOrganisations)
        assertEquals(2, run.interBranchViolations)
        assertTrue(run.needsAttention, "a request whose branches do not net to zero")
    }

    @Test
    fun `what another module found of itself is reported and needs attention`() {
        whenever(journals.run()).thenReturn(
            JournalSweepTally(
                1,
                1,
                0,
                0,
                0,
                0,
                moduleLedgerOrganisations = 1,
                moduleLedgerViolations = 4,
            ),
        )

        val run = sweepWith().run()

        assertEquals(1, run.moduleLedgerOrganisations)
        assertEquals(4, run.moduleLedgerViolations)
        assertTrue(run.needsAttention, "a record that disagrees with the ledger")
    }

    @Test
    fun `projection freshness is reported and a lagging tenant needs attention`() {
        whenever(freshness.measure()).thenReturn(ProjectionFreshness(40, 3, 9))

        val run = sweepWith().run()

        assertEquals(40, run.projectionOrganisations)
        assertEquals(3, run.projectionLaggingOrganisations)
        assertEquals(9, run.projectionMaxLagDays)
        assertEquals(0, run.projectionFreshnessFailed)
        assertTrue(run.needsAttention)
    }

    @Test
    fun `balance watch counts are reported and an account over its threshold needs attention`() {
        whenever(balanceWatch.run()).thenReturn(BalanceWatchTally(12, 2, 1, 0))

        val run = sweepWith().run()

        assertEquals(12, run.balanceWatchAccounts)
        assertEquals(2, run.suspenseOverThreshold)
        assertEquals(1, run.clearingOverThreshold)
        assertEquals(0, run.balanceWatchFailed)
        assertTrue(run.needsAttention)
    }

    @Test
    fun `watched accounts all within their thresholds need no attention`() {
        whenever(balanceWatch.run()).thenReturn(BalanceWatchTally(12, 0, 0, 0))

        assertFalse(sweepWith().run().needsAttention)
    }

    @Test
    fun `a balance that could not be read needs attention`() {
        whenever(balanceWatch.run()).thenReturn(BalanceWatchTally(12, 0, 0, 1))

        assertTrue(sweepWith().run().needsAttention, "a measurement that failed measured nothing")
    }

    @Test
    fun `a tenant set that is all current needs no attention`() {
        whenever(freshness.measure()).thenReturn(ProjectionFreshness(40, 0, 0))

        val run = sweepWith().run()

        assertEquals(40, run.projectionOrganisations)
        assertFalse(run.needsAttention)
    }

    @Test
    fun `a freshness read that throws is counted and stops no other step`() {
        whenever(freshness.measure()).thenThrow(IllegalStateException("boom"))
        whenever(journals.run()).thenReturn(JournalSweepTally(2, 2, 0, 0, 0, 0))

        val run = sweepWith().run()

        assertEquals(1, run.projectionFreshnessFailed)
        assertEquals(0, run.projectionOrganisations)
        assertEquals(2, run.journalOrganisationsSound, "the other steps still ran")
        assertTrue(run.needsAttention, "a measurement that failed measured nothing")
    }

    @Test
    fun `every outcome is counted once and the counts add up to the accounts considered`() {
        val outcomes =
            ScheduledProofOutcome.entries.map { ScheduledProof(it, driftRows = 0) } +
                ScheduledProof(ScheduledProofOutcome.PROJECTION_UNSOUND, 3, 2) +
                ScheduledProof(ScheduledProofOutcome.MATCHED)
        store.accounts = candidates(outcomes.size)
        outcomes.forEachIndexed { index, outcome ->
            whenever(proof.prove(store.accounts[index])).thenReturn(outcome)
        }

        val run = sweepWith().run()

        assertEquals(outcomes.size, run.controlAccounts)
        assertEquals(2, run.matched)
        assertEquals(1, run.toleranceMatched)
        assertEquals(1, run.breaks)
        assertEquals(2, run.projectionUnsound)
        assertEquals(1, run.noProvider)
        assertEquals(1, run.notEligible)
        assertEquals(1, run.failed)
        assertEquals(
            run.controlAccounts,
            run.matched + run.toleranceMatched + run.breaks + run.projectionUnsound +
                run.noProvider + run.notEligible + run.failed,
            "each account is in exactly one count",
        )
        assertEquals(3, run.driftRows)
        assertEquals(2, run.openingChainBreaks)
        assertTrue(run.needsAttention)
    }

    @Test
    fun `positions an owner's own movements contradict need attention though the ledger agrees`() {
        store.accounts = candidates(3)
        whenever(proof.prove(store.accounts[0]))
            .thenReturn(ScheduledProof(ScheduledProofOutcome.MATCHED, positionViolations = 4))
        whenever(proof.prove(store.accounts[1]))
            .thenReturn(ScheduledProof(ScheduledProofOutcome.BREAK, positionViolations = 1))
        whenever(proof.prove(store.accounts[2]))
            .thenReturn(ScheduledProof(ScheduledProofOutcome.MATCHED))

        val run = sweepWith().run()

        assertEquals(2, run.subledgerPositionsUnsound)
        assertEquals(5, run.subledgerPositionViolations)
        assertTrue(run.copy(breaks = 0).needsAttention, "a wrong position is a finding alone")
    }

    @Test
    fun `projections never built are counted across outcomes and alone need no attention`() {
        store.accounts = candidates(3)
        whenever(proof.prove(store.accounts[0])).thenReturn(
            ScheduledProof(ScheduledProofOutcome.MATCHED, projectionNotBuilt = true),
        )
        whenever(proof.prove(store.accounts[1])).thenReturn(
            ScheduledProof(ScheduledProofOutcome.NO_PROVIDER, projectionNotBuilt = true),
        )
        whenever(proof.prove(store.accounts[2]))
            .thenReturn(ScheduledProof(ScheduledProofOutcome.MATCHED))

        val run = sweepWith().run()

        assertEquals(2, run.projectionNotBuilt)
        assertEquals(2, run.matched)
        assertEquals(1, run.noProvider)
        assertFalse(run.needsAttention, "a reconciled account is not a finding: $run")
    }

    @Test
    fun `a growing set is covered within one rotation of its new size`() {
        val limit = 2
        val proven = mutableSetOf<SweepCandidate>()
        whenever(proof.prove(any())).thenAnswer {
            proven += it.getArgument<SweepCandidate>(0)
            ScheduledProof(ScheduledProofOutcome.MATCHED)
        }
        store.accounts = candidates(5)
        val properties = AccountingProofSweepProperties(maxControlAccountsPerRun = limit)
        sweepWith(properties, day = 0).run()

        // Appended accounts change the count, and so the number of windows, between runs.
        store.accounts = candidates(7)
        val start = 1L
        val rotation = (store.accounts.size + limit - 1) / limit
        proven.clear()
        (start until start + rotation).forEach { sweepWith(properties, day = it).run() }

        assertEquals(store.accounts.toSet(), proven, "every account, in one rotation")
    }

    @Test
    fun `foreign accounts are proved after the control accounts and counted by outcome`() {
        store.foreign = foreignCandidates(5)
        val outcomes =
            listOf(
                ForeignProjectionProof(ForeignProofOutcome.SOUND, projectionNotBuilt = true),
                ForeignProjectionProof(ForeignProofOutcome.SOUND),
                ForeignProjectionProof(
                    ForeignProofOutcome.UNSOUND,
                    driftRows = 3,
                    openingChainBreaks = 2,
                ),
                ForeignProjectionProof(ForeignProofOutcome.NOT_ELIGIBLE),
                ForeignProjectionProof.FAILED,
            )
        outcomes.forEachIndexed { index, outcome ->
            whenever(proof.proveProjection(store.foreign[index])).thenReturn(outcome)
        }

        val run = sweepWith().run()

        assertEquals(0, run.controlAccounts, "a foreign account is not a control account")
        assertEquals(5, run.foreignAccounts)
        assertEquals(2, run.foreignProjectionSound)
        assertEquals(1, run.foreignProjectionUnsound)
        assertEquals(1, run.foreignNotEligible)
        assertEquals(1, run.foreignProofsFailed)
        assertEquals(3, run.foreignDriftRows)
        assertEquals(2, run.foreignOpeningChainBreaks)
        assertEquals(1, run.foreignProjectionNotBuilt)
        assertEquals(
            run.foreignAccounts,
            run.foreignProjectionSound + run.foreignProjectionUnsound + run.foreignNotEligible +
                run.foreignProofsFailed,
            "each foreign account is in exactly one count",
        )
        assertTrue(run.needsAttention)
    }

    @Test
    fun `an unsound foreign projection, or a failed foreign proof, needs attention alone`() {
        store.foreign = foreignCandidates(1)
        whenever(proof.proveProjection(store.foreign[0]))
            .thenReturn(ForeignProjectionProof(ForeignProofOutcome.UNSOUND, driftRows = 1))
        assertTrue(sweepWith().run().needsAttention)

        whenever(proof.proveProjection(store.foreign[0])).thenReturn(ForeignProjectionProof.FAILED)
        assertTrue(sweepWith().run().needsAttention)

        whenever(proof.proveProjection(store.foreign[0]))
            .thenReturn(
                ForeignProjectionProof(ForeignProofOutcome.SOUND, projectionNotBuilt = true),
            )
        assertFalse(sweepWith().run().needsAttention, "a projection not built is not a finding")
    }

    @Test
    fun `a foreign account that throws is counted failed and stops none of the others`() {
        store.foreign = foreignCandidates(3)
        whenever(proof.proveProjection(store.foreign[0]))
            .thenReturn(ForeignProjectionProof(ForeignProofOutcome.SOUND))
        whenever(proof.proveProjection(store.foreign[1])).thenThrow(IllegalStateException("boom"))
        whenever(proof.proveProjection(store.foreign[2]))
            .thenReturn(ForeignProjectionProof(ForeignProofOutcome.SOUND))

        val run = sweepWith().run()

        assertEquals(3, run.foreignAccounts)
        assertEquals(2, run.foreignProjectionSound)
        assertEquals(1, run.foreignProofsFailed)
    }

    @Test
    fun `the foreign window is bounded by its own limit and rotates by day`() {
        store.foreign = foreignCandidates(5)
        val properties = AccountingProofSweepProperties(maxForeignAccountsPerRun = 2)
        whenever(proof.proveProjection(any()))
            .thenReturn(ForeignProjectionProof(ForeignProofOutcome.SOUND))

        (0L..3L).forEach { sweepWith(properties, day = it).run() }

        assertEquals(listOf(2 to 0, 2 to 2, 2 to 4, 2 to 0), store.foreignWindowsRead)
        assertTrue(store.windowsRead.all { it.first == 1000 }, "the control window is unchanged")
    }

    @Test
    fun `a clean sweep needs no attention`() {
        store.accounts = candidates(2)
        store.accounts.forEach {
            whenever(proof.prove(it)).thenReturn(ScheduledProof(ScheduledProofOutcome.MATCHED))
        }

        val run = sweepWith().run()

        assertFalse(run.needsAttention)
        assertEquals(2, run.matched)
    }

    @Test
    fun `one account that throws is counted failed and stops none of the others`() {
        store.accounts = candidates(3)
        whenever(proof.prove(store.accounts[0]))
            .thenReturn(ScheduledProof(ScheduledProofOutcome.MATCHED))
        whenever(proof.prove(store.accounts[1])).thenThrow(
            ConflictException(PostingErrorCodes.SNAPSHOT_ISOLATION_UNAVAILABLE, "no snapshot"),
        )
        whenever(proof.prove(store.accounts[2])).thenThrow(IllegalStateException("boom"))

        val run = sweepWith().run()

        assertEquals(3, run.controlAccounts)
        assertEquals(1, run.matched)
        assertEquals(2, run.failed)
    }

    @Test
    fun `a window holds at most the configured accounts and rotates by day`() {
        store.total = 5
        val sweep = sweepWith(AccountingProofSweepProperties(maxControlAccountsPerRun = 2), day = 0)
        sweep.run()
        sweepWith(AccountingProofSweepProperties(maxControlAccountsPerRun = 2), day = 1).run()
        sweepWith(AccountingProofSweepProperties(maxControlAccountsPerRun = 2), day = 2).run()
        sweepWith(AccountingProofSweepProperties(maxControlAccountsPerRun = 2), day = 3).run()

        // Five accounts, two at a time: three windows, then the first again.
        assertEquals(listOf(2 to 0, 2 to 2, 2 to 4, 2 to 0), store.windowsRead)
    }

    @Test
    fun `when everything fits the window is the first and only one`() {
        store.total = 3

        sweepWith(AccountingProofSweepProperties(maxControlAccountsPerRun = 3), day = 41).run()

        assertEquals(listOf(3 to 0), store.windowsRead)
    }

    private fun sweepWith(
        properties: AccountingProofSweepProperties = AccountingProofSweepProperties(),
        day: Long = 0,
    ) = ControlAccountProofSweep(
        store,
        proof,
        properties,
        Clock.fixed(Instant.ofEpochSecond(day * SECONDS_PER_DAY + HOUR), ZoneOffset.UTC),
        journals,
        freshness,
        balanceWatch,
    )

    private fun foreignCandidates(count: Int) =
        List(count) { ForeignSweepCandidate(UUID(2, it.toLong()), UUID(3, it.toLong())) }

    private fun candidates(count: Int) =
        List(count) {
            SweepCandidate(
                UUID(0, it.toLong()),
                UUID(1, it.toLong()),
                ControlSubledgerKind.SUSPENSE,
            )
        }

    /** A store holding [accounts], or reporting [total] of them when only the window matters. */
    private class FakeSweepStore : ControlAccountSweepStore {
        var accounts: List<SweepCandidate> = emptyList()
        var total: Int? = null
        val windowsRead = mutableListOf<Pair<Int, Int>>()

        override fun countControlAccounts(): Int = total ?: accounts.size

        override fun controlAccounts(
            limit: Int,
            offset: Int,
        ): List<SweepCandidate> {
            windowsRead += limit to offset
            return accounts.drop(offset).take(limit)
        }

        var foreign: List<ForeignSweepCandidate> = emptyList()
        val foreignWindowsRead = mutableListOf<Pair<Int, Int>>()

        override fun countForeignAccounts(): Int = foreign.size

        override fun foreignAccounts(
            limit: Int,
            offset: Int,
        ): List<ForeignSweepCandidate> {
            foreignWindowsRead += limit to offset
            return foreign.drop(offset).take(limit)
        }
    }

    private companion object {
        const val SECONDS_PER_DAY = 86_400L
        const val HOUR = 3 * 3_600L + 15 * 60L
    }
}
