package com.finaxis.platform.accounting.application.reconciliation

import com.finaxis.platform.accounting.AccountingBusinessDate
import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.ModuleLedgerProof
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
    fun `the numbering counter is read and the gap proof covers the newest numbers only`() {
        val tenant = UUID(0, 5)
        businessDate(tenant, BUSINESS_DATE)
        store.counters[tenant] =
            NumberingCounterState(highestEntryNumber = 250, counterNextValue = 251)

        val proof =
            proofWith(
                AccountingProofSweepProperties(numberingWindowEntries = 100),
            ).prove(tenant)

        assertEquals(JournalProof(JournalProofOutcome.SOUND), proof)
        assertEquals(listOf(Triple(tenant, 151L, 250L)), store.gapWindows, "the newest 100")
    }

    @Test
    fun `the gap window starts at one while the ledger is shorter than it`() {
        val tenant = UUID(0, 6)
        businessDate(tenant, BUSINESS_DATE)
        store.counters[tenant] = NumberingCounterState(40, 41)

        proofWith().prove(tenant)

        assertEquals(listOf(Triple(tenant, 1L, 40L)), store.gapWindows)
    }

    @Test
    fun `a tenant that has posted nothing is sound and reads no gap window`() {
        val tenant = UUID(0, 7)
        businessDate(tenant, BUSINESS_DATE)
        store.counters[tenant] = NumberingCounterState(0, 1)

        assertEquals(JournalProof(JournalProofOutcome.SOUND), proofWith().prove(tenant))
        assertEquals(emptyList(), store.gapWindows)
    }

    @Test
    fun `a counter that disagrees or is missing is reported, and the journals stay sound`() {
        val behind = UUID(0, 8)
        val missing = UUID(0, 9)
        val ahead = UUID(0, 10)
        listOf(behind, missing, ahead).forEach { businessDate(it, BUSINESS_DATE) }
        store.counters[behind] = NumberingCounterState(10, 10)
        store.counters[missing] = NumberingCounterState(10, null)
        store.counters[ahead] = NumberingCounterState(10, 13)

        listOf(behind, missing, ahead).forEach {
            assertEquals(
                JournalProof(JournalProofOutcome.SOUND, numberingCounterUnsound = true),
                proofWith().prove(it),
            )
        }
    }

    @Test
    fun `gaps and out-of-window postings are counted per tenant and are not journal findings`() {
        val tenant = UUID(0, 11)
        businessDate(tenant, BUSINESS_DATE)
        store.counters[tenant] = NumberingCounterState(10, 11)
        store.gaps[tenant] = List(2) { NumberingGap(4L + it, 3L + it, 1) }
        store.ruleWindow[tenant] = List(3) { ruleWindowFinding(it + 1L) }

        val proof = proofWith().prove(tenant)

        assertEquals(
            JournalProof(
                JournalProofOutcome.SOUND,
                numberingGaps = 2,
                postingRuleWindowViolations = 3,
            ),
            proof,
        )
        assertEquals(
            listOf(Window(tenant, BUSINESS_DATE.minusDays(30), BUSINESS_DATE)),
            store.ruleWindowsProven,
            "the posting-rule proof reads the header proof's window",
        )
    }

    @Test
    fun `the new findings are capped like the journal findings`() {
        val tenant = UUID(0, 12)
        businessDate(tenant, BUSINESS_DATE)
        store.counters[tenant] = NumberingCounterState(500, 501)
        store.gaps[tenant] = List(150) { NumberingGap(it + 2L, it + 1L, 1) }
        store.ruleWindow[tenant] = List(150) { ruleWindowFinding(it + 1L) }

        val proof = proofWith().prove(tenant)

        assertEquals(JournalIntegrityScheduledProof.MAX_FINDINGS, proof.numberingGaps)
        assertEquals(JournalIntegrityScheduledProof.MAX_FINDINGS, proof.postingRuleWindowViolations)
    }

    @Test
    fun `the numbering and rule-window counts are summed per tenant by the sweep`() {
        store.tenants = List(3) { UUID(1, it.toLong()) }
        val proof = mock<JournalIntegrityScheduledProof>()
        whenever(proof.prove(store.tenants[0])).thenReturn(
            JournalProof(
                JournalProofOutcome.SOUND,
                numberingCounterUnsound = true,
                numberingGaps = 2,
            ),
        )
        whenever(proof.prove(store.tenants[1])).thenReturn(
            JournalProof(JournalProofOutcome.SOUND, postingRuleWindowViolations = 4),
        )
        whenever(proof.prove(store.tenants[2])).thenReturn(JournalProof(JournalProofOutcome.SOUND))

        val tally = sweepWith(proof).run()

        assertEquals(1, tally.numberingCounterUnsound)
        assertEquals(1, tally.numberingGapOrganisations)
        assertEquals(2, tally.numberingGaps)
        assertEquals(1, tally.postingRuleWindowOrganisations)
        assertEquals(4, tally.postingRuleWindowViolations)
        assertEquals(3, tally.sound, "none of these is a header finding")
    }

    @Test
    fun `realised-FX findings and a closed year's residue are counted beside the journal proof`() {
        val tenant = UUID(0, 13)
        businessDate(tenant, BUSINESS_DATE)
        store.realised[tenant] = List(2) { realisedFinding(it + 1L) }
        store.yearClose[tenant] = yearResidue(3)

        val proof = proofWith().prove(tenant)

        assertEquals(
            JournalProof(
                JournalProofOutcome.SOUND,
                realisedFxViolations = 2,
                yearCloseProven = true,
                yearCloseViolations = 3,
            ),
            proof,
        )
        assertEquals(
            listOf(Window(tenant, BUSINESS_DATE.minusDays(30), BUSINESS_DATE)),
            store.realisedWindowsProven,
            "the realised-FX proof reads the header proof's window",
        )
    }

    @Test
    fun `inter-branch imbalances are counted beside the journal proof and capped per tenant`() {
        val tenant = UUID(0, 17)
        businessDate(tenant, BUSINESS_DATE)
        store.interBranch[tenant] = List(150) { interBranchFinding(it + 1L) }

        val proof = proofWith().prove(tenant)

        assertEquals(JournalIntegrityScheduledProof.MAX_FINDINGS, proof.interBranchViolations)
        assertEquals(JournalProofOutcome.SOUND, proof.outcome, "not a header finding")
    }

    @Test
    fun `every module is asked over the window and what each found is added up`() {
        val tenant = UUID(0, 18)
        businessDate(tenant, BUSINESS_DATE)
        val asked = mutableListOf<Window>()

        fun module(found: Int) =
            object : ModuleLedgerProof {
                override val sourceModule = "module$found"

                override fun violations(
                    organisationId: UUID,
                    from: LocalDate,
                    to: LocalDate,
                    limit: Int,
                ): Int {
                    asked += Window(organisationId, from, to)
                    return minOf(found, limit)
                }
            }
        val proof =
            JournalIntegrityScheduledProof(
                store,
                businessDates,
                AccountingProofSweepProperties(windowDays = 31),
                listOf(module(2), module(0), module(3)),
            ).prove(tenant)

        assertEquals(JournalProof(JournalProofOutcome.SOUND, moduleLedgerViolations = 5), proof)
        assertEquals(
            List(3) { Window(tenant, BUSINESS_DATE.minusDays(30), BUSINESS_DATE) },
            asked,
        )
    }

    @Test
    fun `the sweep counts tenants with an inter-branch imbalance and the imbalances behind them`() {
        store.tenants = List(3) { UUID(1, it.toLong()) }
        val proof = mock<JournalIntegrityScheduledProof>()
        whenever(proof.prove(store.tenants[0])).thenReturn(
            JournalProof(
                JournalProofOutcome.SOUND,
                interBranchViolations = 2,
                moduleLedgerViolations = 7,
            ),
        )
        whenever(proof.prove(store.tenants[1])).thenReturn(
            JournalProof(JournalProofOutcome.SOUND),
        )
        whenever(proof.prove(store.tenants[2])).thenReturn(
            JournalProof(JournalProofOutcome.SOUND, interBranchViolations = 1),
        )

        val tally = sweepWith(proof).run()

        assertEquals(2, tally.interBranchOrganisations)
        assertEquals(3, tally.interBranchViolations)
        assertEquals(1, tally.moduleLedgerOrganisations)
        assertEquals(7, tally.moduleLedgerViolations)
        assertEquals(3, tally.sound, "none of these is a header finding")
    }

    @Test
    fun `a clean closed year is proven, and a tenant with no closed year is not`() {
        val clean = UUID(0, 14)
        val none = UUID(0, 15)
        businessDate(clean, BUSINESS_DATE)
        businessDate(none, BUSINESS_DATE)
        store.yearClose[clean] = yearResidue(0)

        assertEquals(
            JournalProof(JournalProofOutcome.SOUND, yearCloseProven = true),
            proofWith().prove(clean),
        )
        assertEquals(JournalProof(JournalProofOutcome.SOUND), proofWith().prove(none))
    }

    @Test
    fun `the realised-FX and year-close findings are capped per tenant`() {
        val tenant = UUID(0, 16)
        businessDate(tenant, BUSINESS_DATE)
        store.realised[tenant] = List(150) { realisedFinding(it + 1L) }
        store.yearClose[tenant] = yearResidue(150)

        val proof = proofWith().prove(tenant)

        assertEquals(JournalIntegrityScheduledProof.MAX_FINDINGS, proof.realisedFxViolations)
        assertEquals(JournalIntegrityScheduledProof.MAX_FINDINGS, proof.yearCloseViolations)
    }

    @Test
    fun `the sweep sums the realised-FX and year-close counts per tenant`() {
        store.tenants = List(3) { UUID(1, it.toLong()) }
        val proof = mock<JournalIntegrityScheduledProof>()
        whenever(proof.prove(store.tenants[0])).thenReturn(
            JournalProof(JournalProofOutcome.SOUND, realisedFxViolations = 2),
        )
        whenever(proof.prove(store.tenants[1])).thenReturn(
            JournalProof(
                JournalProofOutcome.SOUND,
                yearCloseProven = true,
                yearCloseViolations = 5,
            ),
        )
        whenever(proof.prove(store.tenants[2])).thenReturn(
            JournalProof(JournalProofOutcome.SOUND, yearCloseProven = true),
        )

        val tally = sweepWith(proof).run()

        assertEquals(1, tally.realisedFxOrganisations)
        assertEquals(2, tally.realisedFxViolations)
        assertEquals(2, tally.yearCloseYears)
        assertEquals(1, tally.yearCloseOrganisations)
        assertEquals(5, tally.yearCloseViolations)
        assertEquals(3, tally.sound, "neither is a header finding")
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

    private fun ruleWindowFinding(entryNumber: Long) =
        PostingRuleWindowFinding(
            postingRequestId = UUID(3, entryNumber),
            entryNumber = entryNumber,
            postingDate = BUSINESS_DATE,
            postingRuleVersionId = UUID(4, 1),
            versionStatus = "ACTIVE",
        )

    private fun realisedFinding(entryNumber: Long) =
        RealisedFxFinding(
            journalEntryId = UUID(3, entryNumber),
            entryNumber = entryNumber,
            entryType = "SETTLEMENT",
            postingDate = BUSINESS_DATE,
            expectedNet = BigDecimal.TEN,
            actualNet = BigDecimal.ONE,
        )

    private fun interBranchFinding(entryNumber: Long) =
        InterBranchFinding(
            postingRequestId = UUID(5, entryNumber),
            primaryEntryNumber = entryNumber,
            net = BigDecimal.ONE,
        )

    private fun yearResidue(findings: Int) =
        YearCloseResidue(
            fiscalYearId = UUID(4, 1),
            endDate = BUSINESS_DATE,
            findings =
                List(findings) {
                    YearCloseFinding(
                        null,
                        UUID(5, it.toLong()),
                        "4${it}00",
                        "INCOME",
                        BigDecimal.TEN,
                    )
                },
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
        val counters = mutableMapOf<UUID, NumberingCounterState>()
        val gaps = mutableMapOf<UUID, List<NumberingGap>>()
        val ruleWindow = mutableMapOf<UUID, List<PostingRuleWindowFinding>>()
        val gapWindows = mutableListOf<Triple<UUID, Long, Long>>()
        val ruleWindowsProven = mutableListOf<Window>()
        val realised = mutableMapOf<UUID, List<RealisedFxFinding>>()
        val realisedWindowsProven = mutableListOf<Window>()
        val yearClose = mutableMapOf<UUID, YearCloseResidue>()
        val interBranch = mutableMapOf<UUID, List<InterBranchFinding>>()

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

        override fun numberingCounter(organisationId: UUID): NumberingCounterState =
            counters[organisationId] ?: NumberingCounterState(0, 1)

        override fun numberingGaps(
            organisationId: UUID,
            fromEntryNumber: Long,
            toEntryNumber: Long,
            limit: Int,
        ): List<NumberingGap> {
            gapWindows += Triple(organisationId, fromEntryNumber, toEntryNumber)
            return gaps[organisationId].orEmpty().take(limit)
        }

        override fun postingRuleWindowViolations(
            organisationId: UUID,
            from: LocalDate,
            to: LocalDate,
            limit: Int,
        ): List<PostingRuleWindowFinding> {
            ruleWindowsProven += Window(organisationId, from, to)
            return ruleWindow[organisationId].orEmpty().take(limit)
        }

        override fun realisedFxViolations(
            organisationId: UUID,
            from: LocalDate,
            to: LocalDate,
            limit: Int,
        ): List<RealisedFxFinding> {
            realisedWindowsProven += Window(organisationId, from, to)
            return realised[organisationId].orEmpty().take(limit)
        }

        override fun interBranchViolations(
            organisationId: UUID,
            from: LocalDate,
            to: LocalDate,
            limit: Int,
        ): List<InterBranchFinding> = interBranch[organisationId].orEmpty().take(limit)

        override fun yearCloseResidue(
            organisationId: UUID,
            limit: Int,
        ): YearCloseResidue? =
            yearClose[organisationId]?.let { it.copy(findings = it.findings.take(limit)) }
    }

    private companion object {
        const val SECONDS_PER_DAY = 86_400L
        const val HOUR = 3 * 3_600L + 15 * 60L
        val BUSINESS_DATE: LocalDate = LocalDate.of(2026, 8, 31)
    }
}
