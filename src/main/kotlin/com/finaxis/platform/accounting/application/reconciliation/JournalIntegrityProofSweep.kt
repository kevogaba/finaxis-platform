package com.finaxis.platform.accounting.application.reconciliation

import com.finaxis.platform.accounting.config.AccountingProofSweepProperties
import com.finaxis.platform.common.application.ApplicationException
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.Clock
import java.util.UUID

/**
 * What the journal half of one sweep did (#361). Every tenant considered is in exactly one of
 * [sound], [unsound], [notEligible] or [failed], so the four add up to [organisations].
 *
 * @property organisations how many tenants this run considered.
 * @property sound every journal in the window agreed with its lines.
 * @property unsound at least one did not.
 * @property notEligible the tenant had no business date.
 * @property failed the proof threw.
 * @property unsoundJournals the journals behind [unsound], capped per tenant.
 * @property numberingCounterUnsound tenants whose `JOURNAL` counter disagrees with their highest
 * entry number or does not exist (#450).
 * @property numberingGapOrganisations tenants with a gap in their newest entry numbers.
 * @property numberingGaps the gaps behind [numberingGapOrganisations], capped per tenant.
 * @property postingRuleWindowOrganisations tenants with a posting outside its rule version's
 * window.
 * @property postingRuleWindowViolations the postings behind [postingRuleWindowOrganisations],
 * capped per tenant.
 * @property realisedFxOrganisations tenants with a journal whose realised-FX line disagrees with
 * its restated lines (#489).
 * @property realisedFxViolations the journals behind [realisedFxOrganisations], capped per tenant.
 * @property yearCloseYears tenants whose newest closed fiscal year was proven (#370).
 * @property yearCloseOrganisations tenants whose newest closed year still holds a profit-and-loss
 * balance.
 * @property yearCloseViolations the balances behind [yearCloseOrganisations], capped per tenant.
 * @property interBranchOrganisations tenants with a posting across branches whose `INTER_BRANCH`
 * lines do not net to zero (#519, R5).
 * @property interBranchViolations the postings behind [interBranchOrganisations], capped per
 * tenant.
 * @property moduleLedgerOrganisations tenants with a record another module's own proof found to
 * disagree with the ledger (#573).
 * @property moduleLedgerViolations the records behind [moduleLedgerOrganisations], capped per
 * tenant and module.
 */
data class JournalSweepTally(
    val organisations: Int,
    val sound: Int,
    val unsound: Int,
    val notEligible: Int,
    val failed: Int,
    val unsoundJournals: Int,
    val numberingCounterUnsound: Int = 0,
    val numberingGapOrganisations: Int = 0,
    val numberingGaps: Int = 0,
    val postingRuleWindowOrganisations: Int = 0,
    val postingRuleWindowViolations: Int = 0,
    val realisedFxOrganisations: Int = 0,
    val realisedFxViolations: Int = 0,
    val yearCloseYears: Int = 0,
    val yearCloseOrganisations: Int = 0,
    val yearCloseViolations: Int = 0,
    val interBranchOrganisations: Int = 0,
    val interBranchViolations: Int = 0,
    val moduleLedgerOrganisations: Int = 0,
    val moduleLedgerViolations: Int = 0,
) {
    /** Constants. */
    companion object {
        /** A sweep that considered no tenant. */
        val NONE = JournalSweepTally(0, 0, 0, 0, 0, 0)
    }
}

/**
 * Proves a bounded, rotating window of tenants' journals against their lines (#361), each tenant
 * in its own transaction ([JournalIntegrityScheduledProof]), so one tenant's failure stops no
 * other's.
 *
 * The bound and the rotation are the control-account sweep's: at most `maxOrganisationsPerRun`
 * tenants a run, the next window of them each UTC day when there are more ([ProofSweepWindow]). A
 * failure is logged by its code or class name, never its message (the V24 rule).
 */
@Service
class JournalIntegrityProofSweep(
    private val store: JournalIntegrityStore,
    private val proof: JournalIntegrityScheduledProof,
    private val properties: AccountingProofSweepProperties,
    private val clock: Clock,
) {
    /** Proves one window of tenants. The caller decides whether the sweep is enabled. */
    fun run(): JournalSweepTally {
        val limit = properties.maxOrganisationsPerRun
        val total = store.countOrganisations()
        val offset = ProofSweepWindow.offset(total, limit, ProofSweepWindow.day(clock))
        val proofs = store.organisations(limit, offset).map(::proveOne)
        return JournalSweepTally(
            organisations = proofs.size,
            sound = proofs.count { it.outcome == JournalProofOutcome.SOUND },
            unsound = proofs.count { it.outcome == JournalProofOutcome.UNSOUND },
            notEligible = proofs.count { it.outcome == JournalProofOutcome.NOT_ELIGIBLE },
            failed = proofs.count { it.outcome == JournalProofOutcome.FAILED },
            unsoundJournals = proofs.sumOf { it.unsoundJournals },
            numberingCounterUnsound = proofs.count { it.numberingCounterUnsound },
            numberingGapOrganisations = proofs.count { it.numberingGaps > 0 },
            numberingGaps = proofs.sumOf { it.numberingGaps },
            postingRuleWindowOrganisations = proofs.count { it.postingRuleWindowViolations > 0 },
            postingRuleWindowViolations = proofs.sumOf { it.postingRuleWindowViolations },
            realisedFxOrganisations = proofs.count { it.realisedFxViolations > 0 },
            realisedFxViolations = proofs.sumOf { it.realisedFxViolations },
            yearCloseYears = proofs.count { it.yearCloseProven },
            yearCloseOrganisations = proofs.count { it.yearCloseViolations > 0 },
            yearCloseViolations = proofs.sumOf { it.yearCloseViolations },
            interBranchOrganisations = proofs.count { it.interBranchViolations > 0 },
            interBranchViolations = proofs.sumOf { it.interBranchViolations },
            moduleLedgerOrganisations = proofs.count { it.moduleLedgerViolations > 0 },
            moduleLedgerViolations = proofs.sumOf { it.moduleLedgerViolations },
        )
    }

    /** One tenant's proof, or [JournalProofOutcome.FAILED] when it threw. */
    @Suppress("TooGenericExceptionCaught")
    private fun proveOne(organisationId: UUID): JournalProof =
        try {
            proof.prove(organisationId)
        } catch (ex: RuntimeException) {
            log.warn(
                "Journal proof of organisation {} failed: {}",
                organisationId,
                (ex as? ApplicationException)?.code ?: ex.javaClass.name,
            )
            JournalProof(JournalProofOutcome.FAILED)
        }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(JournalIntegrityProofSweep::class.java)
    }
}

/**
 * The window rotation both halves of the sweep share: keeps no cursor, so a restart or a new
 * scheduling server does not reset it. (The same rotation `BoundedRotation` gives lifecycle's
 * jobs.)
 */
internal object ProofSweepWindow {
    private const val SECONDS_PER_DAY = 86_400L

    /** The UTC day number [clock] is on, which picks the window. */
    fun day(clock: Clock): Long = clock.instant().epochSecond / SECONDS_PER_DAY

    /**
     * The offset of the window [day] reads from [total] items, [limit] at a time: `0` when they
     * all fit, else a different window each day.
     */
    fun offset(
        total: Int,
        limit: Int,
        day: Long,
    ): Int {
        if (total <= limit) {
            return 0
        }
        val windows = (total + limit - 1) / limit
        return Math.floorMod(day, windows.toLong()).toInt() * limit
    }
}
