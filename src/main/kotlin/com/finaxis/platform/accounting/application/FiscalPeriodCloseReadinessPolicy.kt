package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.AccountingCloseReadiness
import com.finaxis.platform.accounting.PeriodCloseCheck
import com.finaxis.platform.accounting.application.observability.AccountingTelemetry
import com.finaxis.platform.accounting.application.observability.IntegrityCheck
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.reporting.LedgerReportingQueries
import com.finaxis.platform.accounting.application.revaluation.FxRevaluationCloseCheck
import com.finaxis.platform.accounting.config.AccountingProperties
import com.finaxis.platform.accounting.domain.FiscalPeriodSnapshot
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.common.application.ConflictException
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Whether a fiscal period may be closed, decided **while the caller holds the period's exclusive
 * lock** (#363, COA-02).
 *
 * The lifecycle service's close used to have a permission and a lock timeout and nothing else, so
 * one `fiscal_period.close` holder could close the period containing today's business date (which
 * stops all current-dated posting for the tenant), close period N while N-1 was open, or close
 * with manual journals waiting to post into it. Those are conditions on the *books*, not on the
 * actor, so they live here and not in the service: the service keeps the lock protocol and the
 * transition, and this class answers a single question about a locked period. Anything the
 * service adds later about who may close (a reason, a second actor) sits beside it and does not
 * touch these.
 *
 * ## Why under the lock
 *
 * Every input is read after the period's `FOR UPDATE` was taken, in the same transaction:
 *
 * - **The previous period** is locked `FOR SHARE`, so a reopen of it either committed first (and
 *   the close is refused) or waits for this close to commit. Read without the lock, a reopen
 *   committing between the check and the write would leave a closed period over an open one.
 * - **Pending manual journals** are counted after every posting into this period has finished,
 *   because the close queued behind their shared locks. An approval that was in flight posted
 *   through this very period, so it is no longer pending when it is counted.
 * - **The trial-balance proof** sums the period's journal lines under the same lock that stops a
 *   posting landing in it, so what is recorded is what the close froze.
 *
 * The guards, in the order they are asked (cheap and most informative first):
 *
 * | Guard | Refusal |
 * | --- | --- |
 * | the business date has passed the period's last day, unless overridden | `PERIOD_NOT_ENDED` |
 * | the previous period is `CLOSED` or `LOCKED` | `PERIOD_PREVIOUS_NOT_CLOSED` |
 * | no manual journal awaiting approval would post into it | `PERIOD_PENDING_MANUAL_JOURNALS` |
 * | no control account's latest run is a `BREAK` (if configured) | `PERIOD_RECONCILIATION_BREAK` |
 * | foreign positions are at the closing rate (ADR 0055) | `FX_REVALUATION_NOT_CURRENT` |
 * | no module has work left to post into it | `PERIOD_WORK_OUTSTANDING` |
 * | a final period: its year's other periods are closed | `FISCAL_YEAR_HAS_OPEN_PERIOD` |
 * | a final period: an active retained-earnings account | `RETAINED_EARNINGS_ACCOUNT_MISSING` |
 * | the period's debits equal its credits | `PERIOD_TRIAL_BALANCE_UNBALANCED` |
 *
 * A race the guards do not close: a manual journal *submitted* after the count, because submitting
 * takes no lock on the period. It is then pending against a closed period, its approval is refused
 * with `accounting.fiscal_period_closed`, and the maker rejects it or a reopen releases it.
 */
@Component
// LongParameterList: each collaborator is one guard's read; the policy is the one place they meet.
// TooManyFunctions: one per guard, shared by the close and the read of its problems.
@Suppress("LongParameterList", "TooManyFunctions")
class FiscalPeriodCloseReadinessPolicy(
    private val businessDates: AccountingBusinessDateLookup,
    private val readiness: AccountingCloseReadiness,
    private val predecessors: FiscalPeriodPredecessorStore,
    private val ledger: LedgerReportingQueries,
    private val properties: AccountingProperties,
    private val fxRevaluation: FxRevaluationCloseCheck,
    private val interBranch: InterBranchCloseCheck,
    private val years: FiscalYearStructureStore,
    private val telemetry: AccountingTelemetry = AccountingTelemetry.disabled(),
    private val modules: List<PeriodCloseCheck> = emptyList(),
) {
    /**
     * Refuses the close with a named conflict when any guard fails, or returns the evidence it
     * recorded when all pass. [period] must be the snapshot read under the exclusive lock.
     * [beforePeriodEnd] is the caller's explicit override of the first guard, and of that guard
     * only: no override reaches the others.
     */
    fun requireReady(
        period: FiscalPeriodSnapshot,
        beforePeriodEnd: Boolean,
    ): FiscalPeriodCloseEvidence {
        val businessDate = businessDateOf(period)
        val ended = businessDate.isAfter(period.endDate)
        val year = finalPositionOf(period)
        requireEnded(ended, beforePeriodEnd, year)
        requireClosed(predecessors.lockPrecedingForShare(period))
        val open =
            readiness.periodCloseSnapshot(
                period.key.organisationId,
                period.startDate,
                period.endDate,
                businessDate,
            )
        requireNothingAwaitingApproval(open.pendingApprovalManualJournals)
        requireNoBreakWhereRequired(open.latestBreakRuns)
        // Decision 7 of ADR 0055, recomputed here under the exclusive lock and against the snapshot
        // read under it, never before the lock: a check that read first would be the race ADR 0022
        // exists to prevent.
        val accountsRevalued = fxRevaluation.requireCurrent(period)
        // A posting across branches leaves its INTER_BRANCH account at zero or it is unbalanced
        // (#519, R5); asked under the same lock, before any year rule, as the revaluation is.
        interBranch.requireNetZero(period)
        requireNoModuleWork(period)
        // The year rules come after the revaluation guard and before any closing journal is built
        // (ADR 0059 decision 5): the journals touch only income, expense and equity accounts, so
        // they cannot make a passing revaluation guard stale.
        year?.let {
            requireYearsOtherPeriodsClosed(it)
            requireRetainedEarnings(period)
        }
        return proofOf(period, businessDate, overridden = !ended, accountsRevalued)
            .copy(yearEnd = year)
    }

    /**
     * Everything [requireReady] would refuse [period] for as the books stand, in the order it
     * asks, so a person learns of it before asking a second one to approve the close. It takes no
     * lock and records no integrity violation, because nothing is refused: the close asks again
     * under the period's lock and that answer is the one that counts. Without a business date no
     * other condition can be judged. A new guard joins both functions.
     */
    fun problemsOf(
        period: FiscalPeriodSnapshot,
        beforePeriodEnd: Boolean,
    ): List<ConflictException> {
        val businessDate =
            try {
                businessDateOf(period)
            } catch (unavailable: ConflictException) {
                return listOf(unavailable)
            }
        val year = finalPositionOf(period)
        val open =
            readiness.periodCloseSnapshot(
                period.key.organisationId,
                period.startDate,
                period.endDate,
                businessDate,
            )
        val guards =
            listOf<() -> Unit>(
                { requireEnded(businessDate.isAfter(period.endDate), beforePeriodEnd, year) },
                { requireClosed(predecessors.findPreceding(period)) },
                { requireNothingAwaitingApproval(open.pendingApprovalManualJournals) },
                { requireNoBreakWhereRequired(open.latestBreakRuns) },
                { fxRevaluation.requireCurrent(period) },
                { interBranch.requireNetZero(period) },
                { requireNoModuleWork(period) },
                { if (year != null) requireYearsOtherPeriodsClosed(year) },
                { if (year != null) requireRetainedEarnings(period) },
                { requireBalanced(totalsOf(period)) },
            )
        return guards.mapNotNull { guard ->
            try {
                guard()
                null
            } catch (refusal: ConflictException) {
                refusal
            }
        }
    }

    /** The period's place in its year when it is the final one, which has rules of its own. */
    private fun finalPositionOf(period: FiscalPeriodSnapshot): FiscalYearPosition? =
        years.positionOf(period)?.takeIf { it.isFinalPeriod }

    /**
     * No override reaches the final period of a [year]: its close posts the year's closing
     * journals dated the year's last day, which the business date has to have passed (ADR 0059
     * decision 5).
     */
    private fun requireEnded(
        ended: Boolean,
        beforePeriodEnd: Boolean,
        year: FiscalYearPosition?,
    ) {
        if (!ended && (!beforePeriodEnd || year != null)) {
            throw ConflictException(
                code = PostingErrorCodes.PERIOD_NOT_ENDED,
                safeDetail = "The business date is still inside this fiscal period.",
            )
        }
    }

    /** A year's final period closes after every other one of it (ADR 0059 decision 5). */
    private fun requireYearsOtherPeriodsClosed(year: FiscalYearPosition) {
        if (year.otherPeriodsNotClosed > 0) {
            throw ConflictException(
                code = PostingErrorCodes.FISCAL_YEAR_HAS_OPEN_PERIOD,
                safeDetail =
                    "${year.otherPeriodsNotClosed} other period(s) of this fiscal year are not " +
                        "closed; close them before the year's final period.",
            )
        }
    }

    /** A year-end close needs the account its net earnings go to (ADR 0059 decision 5). */
    private fun requireRetainedEarnings(period: FiscalPeriodSnapshot) {
        if (!years.hasActiveRetainedEarnings(period.key.organisationId)) {
            throw ConflictException(
                code = PostingErrorCodes.RETAINED_EARNINGS_ACCOUNT_MISSING,
                safeDetail =
                    "The organisation has no active retained-earnings account designated; " +
                        "designate one before closing a fiscal year.",
            )
        }
    }

    private fun requireNothingAwaitingApproval(pending: Long) {
        if (pending > 0) {
            throw ConflictException(
                code = PostingErrorCodes.PERIOD_PENDING_MANUAL_JOURNALS,
                safeDetail =
                    "$pending manual journal(s) awaiting approval would post into this fiscal " +
                        "period; decide them before closing.",
            )
        }
    }

    /** Interest of the period's last days, say, that a module has still to post (ADR 0068 N5). */
    private fun requireNoModuleWork(period: FiscalPeriodSnapshot) {
        modules
            .firstNotNullOfOrNull {
                it.outstanding(period.key.organisationId, period.startDate, period.endDate)
            }?.let { throw ConflictException(PostingErrorCodes.PERIOD_WORK_OUTSTANDING, it) }
    }

    private fun requireNoBreakWhereRequired(breaks: Long) {
        if (properties.closeRequiresNoReconciliationBreak && breaks > 0) {
            throw ConflictException(
                code = PostingErrorCodes.PERIOD_RECONCILIATION_BREAK,
                safeDetail =
                    "$breaks control account(s) have an unresolved reconciliation break; " +
                        "resolve them before closing.",
            )
        }
    }

    private fun businessDateOf(period: FiscalPeriodSnapshot) =
        businessDates.currentBusinessDate(period.key.organisationId)?.businessDate
            ?: throw ConflictException(
                code = PostingErrorCodes.BUSINESS_DATE_UNAVAILABLE,
                safeDetail = "The organisation has no initialized business date.",
            )

    private fun requireClosed(previous: FiscalPeriodSnapshot?) {
        if (previous != null &&
            previous.status != FiscalPeriodStatus.CLOSED &&
            previous.status != FiscalPeriodStatus.LOCKED
        ) {
            throw ConflictException(
                code = PostingErrorCodes.PERIOD_PREVIOUS_NOT_CLOSED,
                safeDetail =
                    "The fiscal period before this one (${previous.startDate} to " +
                        "${previous.endDate}) is ${previous.status}; close it first.",
            )
        }
    }

    /**
     * Sums the period's debits and credits and refuses an unbalanced one.
     *
     * `INV-4` makes every journal balance, so equal totals are the expected case and unequal ones
     * are evidence that something upstream is wrong: closing over it would freeze the fault.
     */
    private fun proofOf(
        period: FiscalPeriodSnapshot,
        businessDate: LocalDate,
        overridden: Boolean,
        accountsRevalued: Int,
    ): FiscalPeriodCloseEvidence {
        val totals = totalsOf(period)
        if (!totals.balance) {
            // Recorded only here, where the close is actually refused: the readiness report never
            // reaches this guard, [problemsOf] refuses nothing, and one close attempt reaches it
            // once (ADR 0052, decision 9).
            telemetry.integrityViolation(
                IntegrityCheck.PERIOD_CLOSE_TRIAL_BALANCE,
                period.key.organisationId,
                period.key.fiscalPeriodId,
            )
        }
        requireBalanced(totals)
        return FiscalPeriodCloseEvidence(
            periodStart = period.startDate,
            periodEnd = period.endDate,
            businessDate = businessDate,
            debitTotal = totals.debit,
            creditTotal = totals.credit,
            accountsMoved = totals.accountsMoved,
            periodEndOverridden = overridden,
            accountsRevalued = accountsRevalued,
        )
    }

    private fun requireBalanced(totals: PeriodTotals) {
        if (!totals.balance) {
            throw ConflictException(
                code = PostingErrorCodes.PERIOD_TRIAL_BALANCE_UNBALANCED,
                safeDetail =
                    "The journals of this fiscal period do not balance; the ledger needs " +
                        "investigation before the period can be closed.",
            )
        }
    }

    /**
     * A single tenant-wide aggregate over `idx_journal_line_account_date`, one range per account
     * that moved, so the cost is the period's activity and not the chart's size.
     */
    private fun totalsOf(period: FiscalPeriodSnapshot): PeriodTotals {
        val movements =
            ledger.movementsByAccount(
                period.key.organisationId,
                null,
                period.startDate,
                period.endDate,
            )
        return PeriodTotals(
            debit = movements.fold(BigDecimal.ZERO) { sum, movement -> sum.add(movement.debit) },
            credit = movements.fold(BigDecimal.ZERO) { sum, movement -> sum.add(movement.credit) },
            accountsMoved = movements.size,
        )
    }

    /** What the period's journals sum to. */
    private class PeriodTotals(
        val debit: BigDecimal,
        val credit: BigDecimal,
        val accountsMoved: Int,
    ) {
        val balance: Boolean = debit.compareTo(credit) == 0
    }
}
