package com.finaxis.platform.accounting.application.reporting

import java.time.LocalDate

/**
 * The dates of a statement's prior-year comparative (ADR 0061 W6, #526): the same day of the same
 * month a year earlier, except that a month's last day maps to that month's last day.
 */
internal object ComparativeDates {
    /** [date] a year earlier. */
    fun priorYear(date: LocalDate): LocalDate {
        val earlier = date.minusYears(1)
        return if (date.dayOfMonth == date.lengthOfMonth()) {
            earlier.withDayOfMonth(earlier.lengthOfMonth())
        } else {
            earlier
        }
    }

    /**
     * The window a year before `fromDate..toDate`: it starts the day after the prior date of the
     * window's opening, so it starts from the balance sheet that is a year older. It is empty,
     * its start after its end, for a window of the leap day alone.
     */
    fun window(
        fromDate: LocalDate,
        toDate: LocalDate,
    ): Pair<LocalDate, LocalDate> =
        priorYear(fromDate.minusDays(1)).plusDays(1) to priorYear(toDate)
}
