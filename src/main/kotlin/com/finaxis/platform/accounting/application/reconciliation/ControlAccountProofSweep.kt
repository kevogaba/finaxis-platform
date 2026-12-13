package com.finaxis.platform.accounting.application.reconciliation

import com.finaxis.platform.accounting.AccountingProofSweep
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.ProofSweepRun
import com.finaxis.platform.accounting.application.observability.AccountingTelemetry
import com.finaxis.platform.accounting.config.AccountingProofSweepProperties
import com.finaxis.platform.common.application.ApplicationException
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.Clock
import java.util.UUID

/** One control account the sweep may prove: its tenant, its account and its sub-ledger class. */
data class SweepCandidate(
    val organisationId: UUID,
    val accountId: UUID,
    val kind: ControlSubledgerKind,
)

/**
 * Enumerates the control accounts the scheduled sweep proves.
 *
 * Deliberately cross-tenant: the sweep is the platform's own job, like the scheduled advance and
 * the audit retention job, and every proof it starts from a candidate is tenant-scoped. Bounded by
 * `limit` and ordered so that a new control account joins at the end and never moves one already
 * there (#392): the window is an offset, so an order that inserted in the middle would push the
 * account at a window's edge into the window already proven and skip it for a rotation.
 */
interface ControlAccountSweepStore {
    /** How many control accounts exist across every tenant. */
    fun countControlAccounts(): Int

    /** The control accounts in creation (id) order, skipping [offset], at most [limit]. */
    fun controlAccounts(
        limit: Int,
        offset: Int,
    ): List<SweepCandidate>
}

/**
 * The scheduled detective control (#362, RUL-12, BAL-06): proves a bounded window of control
 * accounts on every run, so INV-14 and the daily-balance projection's integrity are checked
 * whether or not a person remembers to.
 *
 * What it does for one account is [ControlAccountScheduledProof]'s: drift proof and opening-chain
 * proof first, then the reconciliation only if both were clean. What this class adds is the
 * bound and the isolation. A run takes at most `maxControlAccountsPerRun` accounts, the next window
 * of them each UTC day when more exist, so every account is reached and none starves behind the
 * ones ahead of it. Each account is its own transaction, so one tenant's failure rolls back only
 * its own proof and never stops another's, and no transaction is open across tenants: nothing here
 * holds a lock, because every read is a snapshot read and the one write is an evidence row.
 *
 * Then the journal half ([JournalIntegrityProofSweep], #361): a bounded window of tenants, each
 * tenant's journals proven against their lines. It runs whether or not a tenant has a control
 * account, because a journal that does not balance is a defect in any ledger.
 *
 * The returned [ProofSweepRun] is the export: counts a monitoring rule can alert on. A failure is
 * logged by its code or class name, never its message (the V24 rule), because a message can carry
 * SQL or data.
 */
@Service
class ControlAccountProofSweep(
    private val candidates: ControlAccountSweepStore,
    private val proof: ControlAccountScheduledProof,
    private val properties: AccountingProofSweepProperties,
    private val clock: Clock,
    private val journals: JournalIntegrityProofSweep,
    private val telemetry: AccountingTelemetry = AccountingTelemetry.disabled(),
) : AccountingProofSweep {
    override fun run(): ProofSweepRun {
        if (!properties.enabled) {
            return ProofSweepRun.NONE
        }
        val limit = properties.maxControlAccountsPerRun
        val total = candidates.countControlAccounts()
        val offset = ProofSweepWindow.offset(total, limit, ProofSweepWindow.day(clock))
        val window = candidates.controlAccounts(limit, offset)

        val tally = Tally()
        window.forEach { tally.add(proveOne(it)) }
        val run = tally.toRun(window.size, journals.run())
        report(run, total)
        telemetry.sweepRun(run)
        return run
    }

    /**
     * One account's proof, or [ScheduledProof.FAILED] when it threw.
     *
     * Any runtime failure is caught here so one account's cannot stop the rest of the window; the
     * next run tries it again, and the count is what an alert reads.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun proveOne(candidate: SweepCandidate): ScheduledProof =
        try {
            proof.prove(candidate)
        } catch (ex: RuntimeException) {
            log.warn(
                "Proof sweep of control account {} of organisation {} failed: {}",
                candidate.accountId,
                candidate.organisationId,
                (ex as? ApplicationException)?.code ?: ex.javaClass.name,
            )
            ScheduledProof.FAILED
        }

    private fun report(
        run: ProofSweepRun,
        total: Int,
    ) {
        val format =
            "Accounting proof sweep: {} of {} control account(s): matched {}, tolerance-matched " +
                "{}, breaks {}, projection unsound {} ({} drift row(s), {} opening-chain " +
                "break(s)), no provider {}, not eligible {}, failed {}; projection not built {}; " +
                "journals of {} tenant(s): sound {}, unsound {} ({} journal(s)), not " +
                "eligible {}, failed {}"
        val arguments =
            arrayOf<Any>(
                run.controlAccounts,
                total,
                run.matched,
                run.toleranceMatched,
                run.breaks,
                run.projectionUnsound,
                run.driftRows,
                run.openingChainBreaks,
                run.noProvider,
                run.notEligible,
                run.failed,
                run.projectionNotBuilt,
                run.journalOrganisations,
                run.journalOrganisationsSound,
                run.journalOrganisationsUnsound,
                run.unsoundJournals,
                run.journalOrganisationsNotEligible,
                run.journalProofsFailed,
            )
        if (run.needsAttention) {
            log.warn(format, *arguments)
        } else {
            log.info(format, *arguments)
        }
    }

    /** Adds the outcomes of one run up. */
    private class Tally {
        private val counts = mutableMapOf<ScheduledProofOutcome, Int>()
        private var drift = 0
        private var chain = 0
        private var notBuilt = 0

        fun add(result: ScheduledProof) {
            counts.merge(result.outcome, 1, Int::plus)
            drift += result.driftRows
            chain += result.openingChainBreaks
            if (result.projectionNotBuilt) {
                notBuilt++
            }
        }

        fun toRun(
            considered: Int,
            journals: JournalSweepTally,
        ) = ProofSweepRun(
            controlAccounts = considered,
            matched = count(ScheduledProofOutcome.MATCHED),
            toleranceMatched = count(ScheduledProofOutcome.TOLERANCE_MATCHED),
            breaks = count(ScheduledProofOutcome.BREAK),
            projectionUnsound = count(ScheduledProofOutcome.PROJECTION_UNSOUND),
            noProvider = count(ScheduledProofOutcome.NO_PROVIDER),
            notEligible = count(ScheduledProofOutcome.NOT_ELIGIBLE),
            failed = count(ScheduledProofOutcome.FAILED),
            driftRows = drift,
            openingChainBreaks = chain,
            projectionNotBuilt = notBuilt,
            journalOrganisations = journals.organisations,
            journalOrganisationsSound = journals.sound,
            journalOrganisationsUnsound = journals.unsound,
            journalOrganisationsNotEligible = journals.notEligible,
            journalProofsFailed = journals.failed,
            unsoundJournals = journals.unsoundJournals,
        )

        private fun count(outcome: ScheduledProofOutcome) = counts[outcome] ?: 0
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(ControlAccountProofSweep::class.java)
    }
}
