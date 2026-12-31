package com.finaxis.platform.lending.domain

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.temporal.ChronoUnit

private const val YEAR = 365L
private const val LEAP_YEAR = 366L
private const val BANK_YEAR = 360L
private const val BANK_MONTH = 30
private val HUNDRED = BigDecimal(100)

/** A part of a year as an exact fraction, so that nothing is rounded before the interest is. */
data class YearPart(
    /** The parts. */
    val parts: Long,
    /** How many of them make a year. */
    val basis: Long,
) {
    /** What [principal] earns in this time at [ratePercent] a year, rounded once to [scale]. */
    fun interestOn(
        principal: BigDecimal,
        ratePercent: BigDecimal,
        scale: Int,
    ): BigDecimal =
        (principal * ratePercent * BigDecimal(parts))
            .divide(HUNDRED * BigDecimal(basis), scale, RoundingMode.HALF_EVEN)
}

/**
 * The part of a year from [from] until the day before [until]. Two times that follow each other
 * always add up to the whole, so a period may be worked out in any pieces. Months of 30 days count
 * the 31st as the 30th, and February as it is.
 */
fun DayCount.partOfYear(
    from: LocalDate,
    until: LocalDate,
): YearPart {
    val days = ChronoUnit.DAYS.between(from, until)
    return when (this) {
        DayCount.ACTUAL_365 -> {
            YearPart(days, YEAR)
        }

        DayCount.ACTUAL_360 -> {
            YearPart(days, BANK_YEAR)
        }

        DayCount.ACTUAL_ACTUAL -> {
            val leap = leapYearDays(from, until)
            YearPart((days - leap) * LEAP_YEAR + leap * YEAR, YEAR * LEAP_YEAR)
        }

        DayCount.THIRTY_360 -> {
            YearPart(bankDay(until) - bankDay(from), BANK_YEAR)
        }
    }
}

/** How many of the days from [from] until the day before [until] are in a leap year. */
private fun leapYearDays(
    from: LocalDate,
    until: LocalDate,
): Long =
    (from.year..until.year).sumOf { year ->
        val first = LocalDate.ofYearDay(year, 1)
        if (first.isLeapYear) {
            ChronoUnit.DAYS.between(maxOf(from, first), minOf(until, first.plusYears(1)))
        } else {
            0L
        }
    }

/** The number of [day] in years of twelve months of 30 days. */
private fun bankDay(day: LocalDate): Long {
    val months = day.year * BANK_YEAR / BANK_MONTH + day.monthValue
    return months * BANK_MONTH + minOf(day.dayOfMonth, BANK_MONTH)
}
