package com.finaxis.platform.accounting

import java.time.LocalDate
import java.util.UUID

/**
 * Accounting-owned read port the module that owns the business date consults to tell an operator
 * what accounting work is still open before the tenant starts close-of-business (#168).
 *
 * It answers with three counts, not with journals or runs, so a module that is not accounting never
 * reasons about ledger rows (the same restraint as [AccountingLedgerActivity]), and it is a
 * snapshot: nothing it reports is locked, and a posting or an approval can land the moment after
 * it is read. That is why lifecycle uses it for advice and not for enforcement. See
 * `docs/adr/0038-cob-readiness-and-approval-counts.md`.
 *
 * Accounting declares the port and implements it with a jOOQ read of its own tables, so lifecycle
 * never reads an accounting table. Each count is one bounded, tenant-filtered statement.
 */
interface AccountingCloseReadiness {
    /** The tenant's open accounting work. Read-only, non-locking, tenant-scoped. */
    fun snapshot(organisationId: UUID): CloseReadinessSnapshot

    /**
     * What stands between one fiscal period and its close (#363, COA-02): the manual journals that
     * would post into `[startDate, endDate]` and are still waiting for a checker, and the control
     * accounts whose latest reconciliation run is a `BREAK`.
     *
     * Non-locking and tenant-scoped, like [snapshot]. Accounting's own close policy calls it while
     * it holds the period's exclusive lock, which is what makes the answer the one the close
     * decides on: an approval that was in flight has committed by then, because it posts through
     * the same period and the close waited for it.
     *
     * A journal with no posting date posts on the business date at approval, so it counts when
     * [businessDate] falls inside the period and not otherwise: a period closed before its end,
     * with the business date still in it, would otherwise strand every undated draft.
     */
    fun periodCloseSnapshot(
        organisationId: UUID,
        startDate: LocalDate,
        endDate: LocalDate,
        businessDate: LocalDate,
    ): PeriodCloseReadinessSnapshot

    /**
     * Whether a posting dated [date] would find an open fiscal period, for the module that owns the
     * business date to ask before it moves the date there (#363, COA-14). Read-only, non-locking
     * and tenant-scoped; advice for the scheduled advance, never a gate a posting relies on (the
     * posting's own locking read decides that).
     *
     * A tenant with **no fiscal year and no approved GL account** (`ACTIVE` or `INACTIVE`) is
     * [PostingPeriodAvailability.NO_CALENDAR], not `MISSING`: it has not adopted accounting, and
     * one that cannot post yet has nothing for the advance to protect. A tenant with an approved
     * account but no fiscal year is `MISSING` (#437). That is bounded, tenant-scoped existence
     * reads made only when no period covers [date], and they take no lock: a tenant creating its
     * first year or approving its first account at the same moment is simply protected from the
     * next question on.
     */
    fun postingPeriodAvailability(
        organisationId: UUID,
        date: LocalDate,
    ): PostingPeriodAvailability

    /**
     * Whether the tenant is about to close a fiscal year without the account that close needs
     * (#370, ADR 0059 decision 5): see [RetainedEarningsReadiness]. Read-only, non-locking and
     * tenant-scoped; advice for the close-of-business readiness, never a gate (the year's final
     * period close refuses without the account, under its own lock).
     *
     * A year is *due* from [YEAR_END_LEAD_DAYS] days before its last day until its final period is
     * closed, so a year that has run past its end and was never closed is still due.
     */
    fun retainedEarningsReadiness(
        organisationId: UUID,
        businessDate: LocalDate,
    ): RetainedEarningsReadiness

    /** Constants. */
    companion object {
        /** How many days before a fiscal year ends the retained-earnings advice starts. */
        const val YEAR_END_LEAD_DAYS: Long = 60
    }
}

/**
 * Whether a tenant's year-end close has the designated retained-earnings account it requires.
 */
enum class RetainedEarningsReadiness {
    /** No fiscal year is due for its close yet, or the tenant has no fiscal year. */
    NOT_DUE,

    /** A year is due and an `ACTIVE` account carries the `RETAINED_EARNINGS` designation. */
    DESIGNATED,

    /** A year is due and no `ACTIVE` account carries the designation: its close will be refused. */
    MISSING,
}

/**
 * Whether the fiscal calendar can take a posting on one date.
 *
 * Collapses the period lifecycle to the five answers the business-date module needs, so it never
 * reasons about accounting's status vocabulary (the restraint [AccountingBusinessDate] applies in
 * the other direction).
 */
enum class PostingPeriodAvailability {
    /** A period covers the date and is `OPEN`: a posting can land. */
    OPEN,

    /** A period covers the date but is `FUTURE`: provisioned, not yet opened. */
    NOT_YET_OPEN,

    /** A period covers the date and is `CLOSED` or `LOCKED`: nothing can post into it. */
    CLOSED,

    /**
     * No period covers the date, though the tenant has a calendar (a gap, or it has ended) or an
     * approved chart of accounts without one (#437).
     */
    MISSING,

    /**
     * The tenant has no fiscal year **and no approved GL account**: it has not adopted accounting,
     * so the question does not apply to it. Not a gap, and never a reason to hold a business date
     * back. A tenant with an approved chart of accounts but no calendar is [MISSING] instead
     * (#437).
     */
    NO_CALENDAR,
}

/**
 * What accounting still has open against one fiscal period.
 *
 * @property pendingApprovalManualJournals manual journals awaiting a checker that would post into
 * the period. They block a close: once the period is closed their approval fails with
 * `accounting.fiscal_period_closed` and they are stranded until rejected or the period is reopened.
 * @property latestBreakRuns control accounts whose latest reconciliation run, in any scope, is a
 * `BREAK`: the same count [CloseReadinessSnapshot.latestBreakRuns] reports for the tenant.
 */
data class PeriodCloseReadinessSnapshot(
    val pendingApprovalManualJournals: Long,
    val latestBreakRuns: Long,
)

/**
 * What accounting still has open for one tenant.
 *
 * @property pendingApprovalManualJournals manual journals submitted and awaiting a checker. They
 * are the one open item that changes the ledger once decided, so readiness treats them as blocking.
 * @property draftManualJournals manual journals still being prepared; they change nothing until
 * submitted, so readiness only warns.
 * @property latestBreakRuns control accounts whose **latest** reconciliation run, in any one scope
 * (the whole tenant, or one branch), is a `BREAK`. A later run supersedes a break only if it proved
 * the same scope: a matching run of that scope, or the break marked resolved. A run of another
 * scope does not, so proving an empty branch cannot clear a tenant-wide break (#362, RUL-12). An
 * account counts once however many scopes hold a break.
 * @property latestToleranceMatchedRuns control accounts whose latest reconciliation run, in any one
 * scope, is a `MATCHED` whose two balances differ: it passed only because a tolerance covered the
 * difference (#362). Advice that a non-zero difference is being accepted, not a finding to resolve.
 */
data class CloseReadinessSnapshot(
    val pendingApprovalManualJournals: Long,
    val draftManualJournals: Long,
    val latestBreakRuns: Long,
    val latestToleranceMatchedRuns: Long = 0,
)
