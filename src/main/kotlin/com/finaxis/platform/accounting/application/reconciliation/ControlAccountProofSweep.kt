package com.finaxis.platform.accounting.application.reconciliation

import com.finaxis.platform.accounting.AccountingProofSweep
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.ProofSweepRun
import com.finaxis.platform.accounting.application.balances.ProjectionFreshness
import com.finaxis.platform.accounting.application.balances.ProjectionFreshnessProof
import com.finaxis.platform.accounting.application.observability.AccountingTelemetry
import com.finaxis.platform.accounting.application.watch.BalanceWatchSweep
import com.finaxis.platform.accounting.application.watch.BalanceWatchTally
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

/** One foreign-currency account whose projection the sweep proves: its tenant and its account. */
data class ForeignSweepCandidate(
    val organisationId: UUID,
    val accountId: UUID,
)

/**
 * Enumerates the control accounts, and the foreign-currency accounts, the scheduled sweep proves.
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

    /**
     * How many accounts that can hold lines (`ACTIVE` or `INACTIVE`) are outside their tenant's
     * functional currency, across every tenant (ADR 0053 decision 6).
     */
    fun countForeignAccounts(): Int

    /** Those accounts in creation (id) order, skipping [offset], at most [limit]. */
    fun foreignAccounts(
        limit: Int,
        offset: Int,
    ): List<ForeignSweepCandidate>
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
 * The same per-tenant transaction also proves the journal numbering (counter and the newest
 * numbers' gaps) and the posting-rule windows (#450), the realised foreign-exchange line of every
 * journal in the window (#489, ADR 0058) and the zero profit-and-loss balance of the tenant's
 * newest closed fiscal year (#370, ADR 0059).
 *
 * Then the projection's freshness (#451): one cross-tenant aggregate, how many tenants have a
 * settled journal the daily-balance build has not projected and the largest lag, with no tenant
 * named.
 *
 * Then the balance watch (#449): a bounded window of accounts tagged suspense or clearing, each
 * read against the tenant's approved threshold for its kind ([BalanceWatchSweep]), counted by kind
 * with no tenant, account or amount named.
 *
 * Last, the foreign-currency half (#443, ADR 0053 decision 6): a bounded window of accounts outside
 * their tenant's functional currency, each one's projection proven by the same two proofs and with
 * no reconciliation (a foreign account is never a control account), because nothing else would
 * prove a foreign account's own-currency figures unless a person asked.
 *
 * The returned [ProofSweepRun] is the export: counts a monitoring rule can alert on. A failure is
 * logged by its code or class name, never its message (the V24 rule), because a message can carry
 * SQL or data.
 */
@Service
// The sweep is the one orchestrator of every proof family; each is a collaborator of its own.
@Suppress("LongParameterList")
class ControlAccountProofSweep(
    private val candidates: ControlAccountSweepStore,
    private val proof: ControlAccountScheduledProof,
    private val properties: AccountingProofSweepProperties,
    private val clock: Clock,
    private val journals: JournalIntegrityProofSweep,
    private val freshness: ProjectionFreshnessProof,
    private val balanceWatch: BalanceWatchSweep,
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
        val journalTally = journals.run()
        val foreign = proveForeignWindow()
        val foreignTotal = foreign.total
        val freshnessResult = measureFreshness()
        val watch = balanceWatch.run()
        val run = tally.toRun(window.size, journalTally, foreign, freshnessResult, watch)
        report(run, total, foreignTotal)
        telemetry.sweepRun(run)
        return run
    }

    /**
     * How far behind the projection is across every tenant (#451), or [FreshnessResult.FAILED]
     * when the read threw, so a failure here stops no other step and is counted.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun measureFreshness(): FreshnessResult =
        try {
            FreshnessResult(freshness.measure(), failed = false)
        } catch (ex: RuntimeException) {
            log.warn(
                "Projection freshness read failed: {}",
                (ex as? ApplicationException)?.code ?: ex.javaClass.name,
            )
            FreshnessResult.FAILED
        }

    /** The next window of foreign-currency accounts, each proven in its own transaction. */
    private fun proveForeignWindow(): ForeignTally {
        val limit = properties.maxForeignAccountsPerRun
        val total = candidates.countForeignAccounts()
        val offset = ProofSweepWindow.offset(total, limit, ProofSweepWindow.day(clock))
        return ForeignTally(total, candidates.foreignAccounts(limit, offset).map(::proveForeign))
    }

    /** One foreign account's projection proof, or [ForeignProjectionProof.FAILED] when it threw. */
    @Suppress("TooGenericExceptionCaught")
    private fun proveForeign(candidate: ForeignSweepCandidate): ForeignProjectionProof =
        try {
            proof.proveProjection(candidate)
        } catch (ex: RuntimeException) {
            log.warn(
                "Proof sweep of foreign-currency account {} of organisation {} failed: {}",
                candidate.accountId,
                candidate.organisationId,
                (ex as? ApplicationException)?.code ?: ex.javaClass.name,
            )
            ForeignProjectionProof.FAILED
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

    // SLF4J's varargs logging API is the only way to pass the arguments; copied once per sweep. The
    // length is the count of counters in the summary line, not logic.
    @Suppress("SpreadOperator", "LongMethod")
    private fun report(
        run: ProofSweepRun,
        total: Int,
        foreignTotal: Int,
    ) {
        val format =
            "Accounting proof sweep: {} of {} control account(s): matched {}, tolerance-matched " +
                "{}, breaks {}, projection unsound {} ({} drift row(s), {} opening-chain " +
                "break(s)), no provider {}, not eligible {}, failed {}; projection not built {}; " +
                "journals of {} tenant(s): sound {}, unsound {} ({} journal(s)), not " +
                "eligible {}, failed {}; foreign-currency accounts {} of {}: sound {}, " +
                "unsound {} ({} drift row(s), {} opening-chain break(s)), not eligible {}, " +
                "failed {}, projection not built {}; numbering: counter unsound {}, gap " +
                "tenant(s) {} ({} gap(s)); posting-rule window: {} tenant(s), {} posting(s); " +
                "realised FX: {} tenant(s), {} journal(s); year close: {} year(s) proven, {} " +
                "tenant(s) with a balance left ({} scope(s)); " +
                "projection freshness: {} tenant(s) measured, {} behind, max lag {} day(s), " +
                "failed {}"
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
                run.foreignAccounts,
                foreignTotal,
                run.foreignProjectionSound,
                run.foreignProjectionUnsound,
                run.foreignDriftRows,
                run.foreignOpeningChainBreaks,
                run.foreignNotEligible,
                run.foreignProofsFailed,
                run.foreignProjectionNotBuilt,
                run.numberingCounterUnsound,
                run.numberingGapOrganisations,
                run.numberingGaps,
                run.postingRuleWindowOrganisations,
                run.postingRuleWindowViolations,
                run.realisedFxOrganisations,
                run.realisedFxViolations,
                run.yearCloseYears,
                run.yearCloseOrganisations,
                run.yearCloseViolations,
                run.projectionOrganisations,
                run.projectionLaggingOrganisations,
                run.projectionMaxLagDays,
                run.projectionFreshnessFailed,
            )
        if (run.needsAttention) {
            log.warn(format, *arguments)
        } else {
            log.info(format, *arguments)
        }
        reportBalanceWatch(run)
        reportInterBranch(run)
        reportModuleLedger(run)
        reportSubledgerPositions(run)
    }

    /** One line for the owners' stored positions (#557): counts only, never an amount. */
    private fun reportSubledgerPositions(run: ProofSweepRun) {
        val format =
            "Accounting proof sweep: sub-ledger positions: {} control account(s) unsound, " +
                "{} position(s)"
        if (run.subledgerPositionsUnsound > 0) {
            log.warn(format, run.subledgerPositionsUnsound, run.subledgerPositionViolations)
        } else {
            log.info(format, 0, 0)
        }
    }

    /** One line for the inter-branch net-zero step (#519): counts only, never an amount. */
    private fun reportInterBranch(run: ProofSweepRun) {
        val format = "Accounting proof sweep: inter-branch: {} organisation(s), {} request(s)"
        if (run.interBranchOrganisations > 0) {
            log.warn(format, run.interBranchOrganisations, run.interBranchViolations)
        } else {
            log.info(format, 0, 0)
        }
    }

    /** One line for what the other modules proved of themselves (#573): counts only. */
    private fun reportModuleLedger(run: ProofSweepRun) {
        val format = "Accounting proof sweep: module ledgers: {} organisation(s), {} record(s)"
        if (run.moduleLedgerOrganisations > 0) {
            log.warn(format, run.moduleLedgerOrganisations, run.moduleLedgerViolations)
        } else {
            log.info(format, 0, 0)
        }
    }

    private fun reportBalanceWatch(run: ProofSweepRun) {
        val format =
            "Accounting proof sweep: balance watch: {} account(s), suspense over {}, " +
                "clearing over {}, failed {}"
        val attention =
            run.suspenseOverThreshold + run.clearingOverThreshold + run.balanceWatchFailed > 0
        if (attention) {
            log.warn(
                format,
                run.balanceWatchAccounts,
                run.suspenseOverThreshold,
                run.clearingOverThreshold,
                run.balanceWatchFailed,
            )
        } else {
            log.info(format, run.balanceWatchAccounts, 0, 0, 0)
        }
    }

    /** Adds the outcomes of one run up. */
    private class Tally {
        private val counts = mutableMapOf<ScheduledProofOutcome, Int>()
        private var drift = 0
        private var chain = 0
        private var notBuilt = 0
        private var positionsUnsound = 0
        private var positionViolations = 0

        fun add(result: ScheduledProof) {
            counts.merge(result.outcome, 1, Int::plus)
            drift += result.driftRows
            chain += result.openingChainBreaks
            positionViolations += result.positionViolations
            if (result.positionViolations > 0) {
                positionsUnsound++
            }
            if (result.projectionNotBuilt) {
                notBuilt++
            }
        }

        // One named argument per counter of ProofSweepRun, which is what makes it readable; the
        // length is the count of counters, not logic.
        @Suppress("LongMethod")
        fun toRun(
            considered: Int,
            journals: JournalSweepTally,
            foreign: ForeignTally,
            freshness: FreshnessResult,
            watch: BalanceWatchTally,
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
            foreignAccounts = foreign.accounts,
            foreignProjectionSound = foreign.count(ForeignProofOutcome.SOUND),
            foreignProjectionUnsound = foreign.count(ForeignProofOutcome.UNSOUND),
            foreignNotEligible = foreign.count(ForeignProofOutcome.NOT_ELIGIBLE),
            foreignProofsFailed = foreign.count(ForeignProofOutcome.FAILED),
            foreignDriftRows = foreign.driftRows,
            foreignOpeningChainBreaks = foreign.openingChainBreaks,
            foreignProjectionNotBuilt = foreign.notBuilt,
            numberingCounterUnsound = journals.numberingCounterUnsound,
            numberingGapOrganisations = journals.numberingGapOrganisations,
            numberingGaps = journals.numberingGaps,
            postingRuleWindowOrganisations = journals.postingRuleWindowOrganisations,
            postingRuleWindowViolations = journals.postingRuleWindowViolations,
            realisedFxOrganisations = journals.realisedFxOrganisations,
            realisedFxViolations = journals.realisedFxViolations,
            yearCloseYears = journals.yearCloseYears,
            yearCloseOrganisations = journals.yearCloseOrganisations,
            yearCloseViolations = journals.yearCloseViolations,
            interBranchOrganisations = journals.interBranchOrganisations,
            interBranchViolations = journals.interBranchViolations,
            moduleLedgerOrganisations = journals.moduleLedgerOrganisations,
            moduleLedgerViolations = journals.moduleLedgerViolations,
            projectionOrganisations = freshness.value.organisations,
            projectionLaggingOrganisations = freshness.value.lagging,
            projectionMaxLagDays = freshness.value.maxLagDays,
            projectionFreshnessFailed = if (freshness.failed) 1 else 0,
            balanceWatchAccounts = watch.accounts,
            suspenseOverThreshold = watch.suspenseOverThreshold,
            clearingOverThreshold = watch.clearingOverThreshold,
            balanceWatchFailed = watch.failed,
            subledgerPositionsUnsound = positionsUnsound,
            subledgerPositionViolations = positionViolations,
        )

        private fun count(outcome: ScheduledProofOutcome) = counts[outcome] ?: 0
    }

    /** The projection-freshness step's outcome: its numbers, or that it failed. */
    private class FreshnessResult(
        val value: ProjectionFreshness,
        val failed: Boolean,
    ) {
        companion object {
            val FAILED = FreshnessResult(ProjectionFreshness(0, 0, 0), failed = true)
        }
    }

    /** Adds the foreign-currency half's outcomes up. */
    private class ForeignTally(
        val total: Int,
        private val proofs: List<ForeignProjectionProof>,
    ) {
        val accounts: Int get() = proofs.size
        val driftRows: Int get() = proofs.sumOf { it.driftRows }
        val openingChainBreaks: Int get() = proofs.sumOf { it.openingChainBreaks }
        val notBuilt: Int get() = proofs.count { it.projectionNotBuilt }

        fun count(outcome: ForeignProofOutcome) = proofs.count { it.outcome == outcome }
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(ControlAccountProofSweep::class.java)
    }
}
