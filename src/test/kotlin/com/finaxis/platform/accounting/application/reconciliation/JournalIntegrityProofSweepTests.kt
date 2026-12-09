package com.finaxis.platform.accounting.application.reconciliation

import com.finaxis.platform.accounting.AccountingBusinessDate
import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.config.AccountingProofSweepProperties
import com.finaxis.platform.common.application.ConflictException
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The journal half of the scheduled sweep (#361), with fakes: one tenant's proof (its window, its
 * eligibility, what it counts) and the sweep around it (its bound, its rotation, its isolation).
 * The query itself is proven against PostgreSQL by `JournalIntegrityProofIntegrationTests`.
 */
class JournalIntegrityProofSweepTests {
    private val store = FakeJournalStore()
    private val businessDates = mock<AccountingBusinessDateLookup>()

    @Test
    fun `a tenant is proven over the window of posting dates ending on its business date`() {
        val tenant = UUID(0, 1)
        businessDate(tenant, BUSINESS_DATE)

        val proof = proofWith(AccountingProofSweepProperties(windowDays = 31)).prove(tenant)

        assertEquals(JournalProof(JournalProofOutcome.SOUND), proof)
        assertEquals(
            listOf(Window(tenant, BUSINESS_DATE.minusDays(30), BUSINESS_DATE)),
            store.windowsProven,
            "31 days, the business date included",
        )
    }

    @Test
    fun `a tenant whose journals disagree with their lines is unsound and counts them`() {
        val tenant = UUID(0, 2)
        businessDate(tenant, BUSINESS_DATE)
        store.findings[tenant] = List(3) { finding(it + 1L) }

        val proof = proofWith().prove(tenant)

        assertEquals(JournalProof(JournalProofOutcome.UNSOUND, unsoundJournals = 3), proof)
    }

    @Test
    fun `the findings are capped so one broken ledger cannot flood the run`() {
        val tenant = UUID(0, 3)
        businessDate(tenant, BUSINESS_DATE)
        store.findings[tenant] =
            List(JournalIntegrityScheduledProof.MAX_FINDINGS + 5) { finding(it.toLong()) }

        val proof = proofWith().prove(tenant)

        assertEquals(JournalIntegrityScheduledProof.MAX_FINDINGS, proof.unsoundJournals)
    }

    @Test
    fun `a tenant with no business date has no window and is not read`() {
        val proof = proofWith().prove(UUID(0, 4))

        assertEquals(JournalProof(JournalProofOutcome.NOT_ELIGIBLE), proof)
        assertEquals(emptyList(), store.windowsProven)
    }

    @Test
    fun `every outcome is counted once and the counts add up to the tenants considered`() {
        store.tenants = List(4) { UUID(1, it.toLong()) }
        val proof = mock<JournalIntegrityScheduledProof>()
        whenever(proof.prove(store.tenants[0])).thenReturn(JournalProof(JournalProofOutcome.SOUND))
        whenever(proof.prove(store.tenants[1]))
            .thenReturn(JournalProof(JournalProofOutcome.UNSOUND, unsoundJournals = 2))
        whenever(proof.prove(store.tenants[2]))
            .thenReturn(JournalProof(JournalProofOutcome.NOT_ELIGIBLE))
        whenever(proof.prove(store.tenants[3])).thenThrow(
            ConflictException(PostingErrorCodes.SNAPSHOT_ISOLATION_UNAVAILABLE, "no snapshot"),
        )

        val tally = sweepWith(proof).run()

        assertEquals(JournalSweepTally(4, 1, 1, 1, 1, unsoundJournals = 2), tally)
    }

    @Test
    fun `a tenant that throws stops none of the others`() {
        store.tenants = List(3) { UUID(1, it.toLong()) }
        val proof = mock<JournalIntegrityScheduledProof>()
        whenever(proof.prove(store.tenants[0])).thenThrow(IllegalStateException("boom"))
        whenever(proof.prove(store.tenants[1])).thenReturn(JournalProof(JournalProofOutcome.SOUND))
        whenever(proof.prove(store.tenants[2])).thenReturn(JournalProof(JournalProofOutcome.SOUND))

        val tally = sweepWith(proof).run()

        assertEquals(1, tally.failed)
        assertEquals(2, tally.sound)
    }

    @Test
    fun `a window holds at most the configured tenants and rotates by day`() {
        store.total = 5
        val proof = mock<JournalIntegrityScheduledProof>()
        whenever(proof.prove(any())).thenReturn(JournalProof(JournalProofOutcome.SOUND))
        val properties = AccountingProofSweepProperties(maxOrganisationsPerRun = 2)

        (0L..3L).forEach { sweepWith(proof, properties, day = it).run() }

        // Five tenants, two at a time: three windows, then the first again.
        assertEquals(listOf(2 to 0, 2 to 2, 2 to 4, 2 to 0), store.windowsRead)
    }

    @Test
    fun `a growing set of tenants is covered within one rotation of its new size`() {
        val limit = 2
        val proven = mutableSetOf<UUID>()
        val proof = mock<JournalIntegrityScheduledProof>()
        whenever(proof.prove(any())).thenAnswer {
            proven += it.getArgument<UUID>(0)
            JournalProof(JournalProofOutcome.SOUND)
        }
        val properties = AccountingProofSweepProperties(maxOrganisationsPerRun = limit)
        store.tenants = List(5) { UUID(1, it.toLong()) }
        sweepWith(proof, properties, day = 0).run()

        store.tenants = List(7) { UUID(1, it.toLong()) }
        val rotation = (store.tenants.size + limit - 1) / limit
        proven.clear()
        (1L..rotation.toLong()).forEach { sweepWith(proof, properties, day = it).run() }

        assertEquals(store.tenants.toSet(), proven, "every tenant, in one rotation")
    }

    private fun businessDate(
        tenant: UUID,
        date: LocalDate,
    ) {
        whenever(businessDates.currentBusinessDate(tenant))
            .thenReturn(AccountingBusinessDate(tenant, date, postingAllowed = true))
    }

    private fun proofWith(
        properties: AccountingProofSweepProperties = AccountingProofSweepProperties(),
    ) = JournalIntegrityScheduledProof(store, businessDates, properties)

    private fun sweepWith(
        proof: JournalIntegrityScheduledProof,
        properties: AccountingProofSweepProperties = AccountingProofSweepProperties(),
        day: Long = 0,
    ) = JournalIntegrityProofSweep(
        store,
        proof,
        properties,
        Clock.fixed(Instant.ofEpochSecond(day * SECONDS_PER_DAY + HOUR), ZoneOffset.UTC),
    )

    private fun finding(entryNumber: Long) =
        JournalIntegrityFinding(
            journalEntryId = UUID(2, entryNumber),
            entryNumber = entryNumber,
            postingDate = BUSINESS_DATE,
            declaredLines = 2,
            presentLines = 2,
            headerDebit = BigDecimal.TEN,
            headerCredit = BigDecimal.TEN,
            linesDebit = BigDecimal.TEN,
            linesCredit = BigDecimal.ONE,
            divergentLines = 0,
        )

    private data class Window(
        val organisationId: UUID,
        val from: LocalDate,
        val to: LocalDate,
    )

    /** Tenants and their findings in memory, recording every window read. */
    private class FakeJournalStore : JournalIntegrityStore {
        var tenants: List<UUID> = emptyList()
        var total: Int? = null
        val findings = mutableMapOf<UUID, List<JournalIntegrityFinding>>()
        val windowsRead = mutableListOf<Pair<Int, Int>>()
        val windowsProven = mutableListOf<Window>()

        override fun countOrganisations(): Int = total ?: tenants.size

        override fun organisations(
            limit: Int,
            offset: Int,
        ): List<UUID> {
            windowsRead += limit to offset
            return tenants.drop(offset).take(limit)
        }

        override fun headerVersusLines(
            organisationId: UUID,
            from: LocalDate,
            to: LocalDate,
            limit: Int,
        ): List<JournalIntegrityFinding> {
            windowsProven += Window(organisationId, from, to)
            return findings[organisationId].orEmpty().take(limit)
        }
    }

    private companion object {
        const val SECONDS_PER_DAY = 86_400L
        const val HOUR = 3 * 3_600L + 15 * 60L
        val BUSINESS_DATE: LocalDate = LocalDate.of(2026, 8, 31)
    }
}
