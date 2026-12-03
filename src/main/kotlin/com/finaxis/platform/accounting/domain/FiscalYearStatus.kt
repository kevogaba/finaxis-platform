package com.finaxis.platform.accounting.domain

import java.time.LocalDate

/**
 * What a fiscal year's periods say about the year, **derived and never stored** (#363, COA-12).
 *
 * A year carries no status of its own: `V6` leaves it off because a stored value would be a second
 * source of truth for rows that already exist, with nothing to keep the two together. The year is
 * *closed* exactly when it is fully divided into periods and every one of them is `CLOSED` or
 * `LOCKED`. A year with periods missing is not closed however its existing periods stand, because
 * the days nobody divided can still be posted into the moment someone adds a period for them.
 *
 * @property periodCount how many periods the year has.
 * @property coveredDays how many of the year's days its periods cover; equal to the year's length
 * when it is fully divided, since a period cannot overlap another nor leave its year.
 * @property byStatus how many periods the year has in each status, zero included.
 */
data class FiscalYearStatus(
    val periodCount: Int,
    val coveredDays: Long,
    val yearDays: Long,
    val byStatus: Map<FiscalPeriodStatus, Int>,
) {
    /** True when every day of the year belongs to a period. */
    val fullyDivided: Boolean
        get() = periodCount > 0 && coveredDays == yearDays

    /** True when the year is fully divided and every period is `CLOSED` or `LOCKED`. */
    val closed: Boolean
        get() = fullyDivided && unfinished == 0

    private val unfinished: Int
        get() =
            byStatus.getValue(FiscalPeriodStatus.FUTURE) +
                byStatus.getValue(FiscalPeriodStatus.OPEN)

    /** True when the year is fully divided and every period is `LOCKED`: permanently final. */
    val locked: Boolean
        get() = fullyDivided && byStatus.getValue(FiscalPeriodStatus.LOCKED) == periodCount

    /** Derives the status of a year spanning `[start, end]` from its periods. */
    companion object {
        /** Derives the status from each period's bounds and status. */
        fun derive(
            yearStart: LocalDate,
            yearEnd: LocalDate,
            periods: List<FiscalPeriodSnapshot>,
        ): FiscalYearStatus =
            FiscalYearStatus(
                periodCount = periods.size,
                coveredDays =
                    periods.sumOf {
                        it.endDate.toEpochDay() - it.startDate.toEpochDay() +
                            1
                    },
                yearDays = yearEnd.toEpochDay() - yearStart.toEpochDay() + 1,
                byStatus =
                    FiscalPeriodStatus.entries.associateWith { status ->
                        periods.count { it.status == status }
                    },
            )
    }
}
