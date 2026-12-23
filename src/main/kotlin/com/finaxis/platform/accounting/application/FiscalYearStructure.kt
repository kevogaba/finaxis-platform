package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.domain.FiscalPeriodSnapshot
import java.time.LocalDate
import java.util.UUID

/**
 * Where a fiscal period sits in its year, as the year-end close and the reopen rules read it
 * (ADR 0059 decisions 5 and 7). A year carries no status of its own, so everything here is derived
 * from the periods.
 *
 * @property fiscalYearId the year the period belongs to.
 * @property yearStart the year's first day.
 * @property yearEnd the year's last day: the day a year-end `CLOSING` journal is dated.
 * @property isFinalPeriod whether the period ends on [yearEnd], so its close is the year-end close.
 * @property otherPeriodsNotClosed the year's other periods that are neither `CLOSED` nor `LOCKED`.
 * @property finalPeriodClosed whether the year's final period is `CLOSED` or `LOCKED`.
 * @property laterYearClosedPeriods the `CLOSED` or `LOCKED` periods of years that start after this
 *   one ends.
 * @property priorCloses how many times this period has been closed before, counted from its
 *   transition log: the year-end source reference's counter, so a re-close is a new posting.
 * @property appropriated whether a `POSTED` surplus appropriation exists for the year end (#524).
 */
data class FiscalYearPosition(
    val fiscalYearId: UUID,
    val yearStart: LocalDate,
    val yearEnd: LocalDate,
    val isFinalPeriod: Boolean,
    val otherPeriodsNotClosed: Long,
    val finalPeriodClosed: Boolean,
    val laterYearClosedPeriods: Long,
    val priorCloses: Long = 0,
    val appropriated: Boolean = false,
)

/**
 * The read of a period's year that the close and the reopen make, taken **under the period's
 * exclusive lock** by the caller. A separate port from the period store, like
 * [FiscalPeriodPredecessorStore]: it is a sequencing read, not part of the lock protocol. Its
 * sibling reads take no lock of their own, because the close route runs at `SERIALIZABLE`, where a
 * change to a sibling that the read missed is a serialization failure and not a stale answer.
 */
interface FiscalYearStructureStore {
    /** The position of [period] in its year; null when the period's year cannot be found. */
    fun positionOf(period: FiscalPeriodSnapshot): FiscalYearPosition?

    /** Whether the tenant has an `ACTIVE` account designated `RETAINED_EARNINGS` (ADR 0059). */
    fun hasActiveRetainedEarnings(organisationId: UUID): Boolean
}
