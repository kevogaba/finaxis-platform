package com.finaxis.platform.lending.domain

import java.time.LocalDate
import java.time.YearMonth

/** The time an instalment pays the interest of, which ends the day before it is due. */
data class LoanPeriod(
    val from: LocalDate,
    val dueOn: LocalDate,
)

/**
 * When instalments are due (ADR 0069 N6): on the day of the month of the payout, or on the
 * product's own due day, and every so many weeks for a product that counts in weeks. A month that
 * is too short uses its last day. A due date on a holiday stays.
 */
object DueDates {
    /** The [instalments] periods of a loan paid out on [paidOutOn]. */
    fun of(
        repayment: RepaymentTerms,
        paidOutOn: LocalDate,
        instalments: Int,
    ): List<LoanPeriod> {
        val least = paidOutOn.plusDays(repayment.firstInstalmentDays.toLong())
        val months = repayment.frequency.months
        val dates =
            if (months == null) {
                val days = checkNotNull(repayment.frequency.days).toLong()
                val first = maxOf(least, paidOutOn.plusDays(days))
                List(instalments) { first.plusDays(it * days) }
            } else {
                val day = repayment.dueDay ?: paidOutOn.dayOfMonth
                // A fixed due day may shorten the first period, by less than a month.
                val whole = if (repayment.dueDay == null) months else months - 1
                val earliest =
                    maxOf(least, paidOutOn.plusMonths(whole.toLong()), paidOutOn.plusDays(1))
                val first =
                    generateSequence(YearMonth.from(earliest)) { it.plusMonths(1) }
                        .first { it.onDay(day) >= earliest }
                List(instalments) { first.plusMonths(it.toLong() * months).onDay(day) }
            }
        return dates.mapIndexed { index, due ->
            LoanPeriod(if (index == 0) paidOutOn else dates[index - 1], due)
        }
    }

    /**
     * The [instalments] periods that are left of a loan paid out on [paidOutOn], the first of them
     * from [from] until [next]. Later dates keep the loan's day of the month, or the day of [next]
     * where that is another.
     */
    fun following(
        repayment: RepaymentTerms,
        paidOutOn: LocalDate,
        from: LocalDate,
        next: LocalDate,
        instalments: Int,
    ): List<LoanPeriod> {
        val months = repayment.frequency.months
        val agreed = repayment.dueDay ?: paidOutOn.dayOfMonth
        val month = YearMonth.from(next)
        val day = if (month.onDay(agreed) == next) agreed else next.dayOfMonth
        val dates =
            List(instalments) {
                if (months == null) {
                    next.plusDays(it.toLong() * checkNotNull(repayment.frequency.days))
                } else {
                    month.plusMonths(it.toLong() * months).onDay(day)
                }
            }
        return dates.mapIndexed { index, due ->
            LoanPeriod(if (index == 0) from else dates[index - 1], due)
        }
    }

    private fun YearMonth.onDay(day: Int): LocalDate = atDay(minOf(day, lengthOfMonth()))
}
