package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.AccountingCloseReadiness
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
@Suppress("LongParameterList")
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
        val year = years.positionOf(period)?.takeIf { it.isFinalPeriod }
        // No override reaches the final period of a year: its close posts the year's closing
        // journals dated the year's last day, which the business date has to have passed (ADR 0059
        // decision 5).
        if (!ended && (!beforePeriodEnd || year != null)) {
            throw periodNotEnded()
        }
        requirePreviousClosed(period)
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
        // The year rules come after the revaluation guard and before any closing journal is built
        // (ADR 0059 decision 5): the journals touch only income, expense and equity accounts, so
        // they cannot make a passing revaluation guard stale.
        year?.let { requireYearReady(period, it) }
        return proofOf(period, businessDate, overridden = !ended, accountsRevalued)
            .copy(yearEnd = year)
    }

    /**
     * The two rules of a year's final period (ADR 0059 decision 5), read under the period's lock:
     * every other period of the year is `CLOSED` or `LOCKED`, and the tenant has an `ACTIVE`
     * designated retained-earnings account.
     */
    private fun requireYearReady(
        period: FiscalPeriodSnapshot,
        year: FiscalYearPosition,
    ) {
        if (year.otherPeriodsNotClosed > 0) {
            throw ConflictException(
                code = PostingErrorCodes.FISCAL_YEAR_HAS_OPEN_PERIOD,
                safeDetail =
                    "${year.otherPeriodsNotClosed} other period(s) of this fiscal year are not " +
                        "closed; close them before the year's final period.",
            )
        }
        if (!years.hasActiveRetainedEarnings(period.key.organisationId)) {
            throw ConflictException(
                code = PostingErrorCodes.RETAINED_EARNINGS_ACCOUNT_MISSING,
                safeDetail =
                    "The organisation has no active retained-earnings account designated; " +
                        "designate one before closing a fiscal year.",
            )
        }
    }

    private fun periodNotEnded() =
        ConflictException(
            code = PostingErrorCodes.PERIOD_NOT_ENDED,
            safeDetail = "The business date is still inside this fiscal period.",
        )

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

    private fun requirePreviousClosed(period: FiscalPeriodSnapshot) {
        val previous = predecessors.lockPrecedingForShare(period) ?: return
        if (previous.status != FiscalPeriodStatus.CLOSED &&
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
     * are evidence that something upstream is wrong: closing over it would freeze the fault. A
     * single tenant-wide aggregate over `idx_journal_line_account_date`, one range per account that
     * moved, so the cost is the period's activity and not the chart's size.
     */
    private fun proofOf(
        period: FiscalPeriodSnapshot,
        businessDate: LocalDate,
        overridden: Boolean,
        accountsRevalued: Int,
    ): FiscalPeriodCloseEvidence {
        val movements =
            ledger.movementsByAccount(
                period.key.organisationId,
                null,
                period.startDate,
                period.endDate,
            )
        val debit = movements.fold(BigDecimal.ZERO) { sum, movement -> sum.add(movement.debit) }
        val credit = movements.fold(BigDecimal.ZERO) { sum, movement -> sum.add(movement.credit) }
        if (debit.compareTo(credit) != 0) {
            // Recorded only here, where the close is actually refused: the readiness report never
            // reaches this guard, and one close attempt reaches it once (ADR 0052, decision 9).
            telemetry.integrityViolation(
                IntegrityCheck.PERIOD_CLOSE_TRIAL_BALANCE,
                period.key.organisationId,
                period.key.fiscalPeriodId,
            )
            throw ConflictException(
                code = PostingErrorCodes.PERIOD_TRIAL_BALANCE_UNBALANCED,
                safeDetail =
                    "The journals of this fiscal period do not balance; the ledger needs " +
                        "investigation before the period can be closed.",
            )
        }
        return FiscalPeriodCloseEvidence(
            periodStart = period.startDate,
            periodEnd = period.endDate,
            businessDate = businessDate,
            debitTotal = debit,
            creditTotal = credit,
            accountsMoved = movements.size,
            periodEndOverridden = overridden,
            accountsRevalued = accountsRevalued,
        )
    }
}
