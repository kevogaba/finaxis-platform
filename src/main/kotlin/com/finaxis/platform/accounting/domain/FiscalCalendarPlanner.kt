package com.finaxis.platform.accounting.domain

import com.finaxis.platform.common.application.InvalidOperationException
import java.time.LocalDate
import java.time.Month
import java.time.YearMonth
import java.time.format.TextStyle
import java.util.Locale

/**
 * How a new fiscal year is divided into periods (#363, COA-01).
 *
 * A year's bounds are **derived from its layout** and never supplied beside it, so the two cannot
 * disagree: a layout that says "twelve calendar months from July" has one possible end date. Every
 * layout produces a contiguous set that begins on the year's first day and ends on its last, which
 * is what makes "no gap inside a year" true by construction rather than by a check someone forgets.
 *
 * The first revision of the calendar service accepted a start date, an end date and a period count
 * and cut the span into equal day blocks, the remainder falling to the last. Twelve "monthly"
 * periods of a 365-day year came out as 30-day blocks (period 2 ran 31 January to 1 March) with a
 * 35-day last period, so no statutory month-end report could line up with them. A calendar month
 * is not a fixed number of days, so no count of equal blocks can be one.
 */
sealed interface FiscalYearLayout {
    /**
     * Twelve calendar months. The year begins on the first day of [startMonth] in [startYear] and
     * ends on the last day of the eleventh month after it, so a July start gives July to June.
     * Each period is exactly one calendar month: leap Februaries and 30- and 31-day months fall
     * out of the calendar and not out of arithmetic.
     */
    data class CalendarMonths(
        val startYear: Int,
        val startMonth: Month = Month.JANUARY,
    ) : FiscalYearLayout

    /**
     * A retail-style week calendar: [pattern] divides 52 weeks (364 days) beginning on [startDate],
     * or 53 weeks (371 days) when [fiftyThirdWeek] is set, the extra week going to the last period.
     * The caller chooses the first day, and with it the weekday every week begins on.
     */
    data class WeekPattern(
        val startDate: LocalDate,
        val pattern: WeekPatternKind,
        val fiftyThirdWeek: Boolean = false,
    ) : FiscalYearLayout

    /**
     * Boundaries the caller supplies, validated rather than generated: the first period starts the
     * year and the last ends it, and each begins the day after the one before ends. This is the
     * layout for a short first year that starts at go-live, or for any calendar the two above
     * cannot express.
     */
    data class Explicit(
        val periods: List<ExplicitPeriod>,
    ) : FiscalYearLayout
}

private const val QUARTERS_PER_YEAR = 4
private const val FOUR_WEEK_PERIODS_PER_YEAR = 13
private const val FOUR_WEEKS = 4
private const val FIVE_WEEKS = 5

/** A named division of 52 weeks into periods. */
enum class WeekPatternKind(
    /** The length of each period, in weeks, in order. */
    val weeksPerPeriod: List<Int>,
) {
    /** Twelve periods of 4, 4 and 5 weeks, four times over: a 13-week quarter each. */
    FOUR_FOUR_FIVE(
        List(QUARTERS_PER_YEAR) { listOf(FOUR_WEEKS, FOUR_WEEKS, FIVE_WEEKS) }.flatten(),
    ),

    /** Thirteen periods of four weeks. */
    THIRTEEN_FOUR_WEEK(List(FOUR_WEEK_PERIODS_PER_YEAR) { FOUR_WEEKS }),
}

/** One period of an [FiscalYearLayout.Explicit] layout; a null [name] takes the default. */
data class ExplicitPeriod(
    val startDate: LocalDate,
    val endDate: LocalDate,
    val name: String? = null,
)

/** One period a plan will create, numbered from 1. */
data class PlannedPeriod(
    val number: Int,
    val name: String,
    val startDate: LocalDate,
    val endDate: LocalDate,
)

/** A year's derived bounds and the contiguous periods that tile them. */
data class FiscalYearPlan(
    val startDate: LocalDate,
    val endDate: LocalDate,
    val periods: List<PlannedPeriod>,
)

/** The number and first day the next period appended to a year must carry. */
data class NextPeriodSlot(
    val number: Int,
    val startDate: LocalDate,
)

/**
 * Plans fiscal years from a layout, and owns the published calendar codes. Pure: no persistence, no
 * clock, no permission checks, so every rule is unit-testable without Spring. Appending to a year
 * that is not fully divided is [FiscalYearTiling].
 */
object FiscalCalendarPlanner {
    /** A year, a period or a layout whose bounds are inverted, out of range or incoherent. */
    const val CALENDAR_BOUNDS = "accounting.fiscal_calendar_bounds_invalid"

    /** A period is not the next one of its year: wrong number, or not the day after the last. */
    const val PERIOD_NOT_CONTIGUOUS = "accounting.fiscal_period_not_contiguous"

    /** A period lies outside the bounds of the year it belongs to. */
    const val PERIOD_OUTSIDE_YEAR = "accounting.fiscal_period_outside_year"

    /** A period spans more days than a report can cover. */
    const val PERIOD_TOO_LONG = "accounting.fiscal_period_too_long"

    /** A year has no periods or more than [MAX_PERIODS_PER_YEAR]. */
    const val PERIOD_COUNT_INVALID = "accounting.fiscal_calendar_period_count_invalid"

    /** A period name is blank or too long. */
    const val PERIOD_NAME_INVALID = "accounting.fiscal_period_name_invalid"

    /** A year spans more than [MAX_YEAR_DAYS] days (COA-17). */
    const val YEAR_TOO_LONG = "accounting.fiscal_year_too_long"

    /** A period must be at least a day, and no calendar needs finer division than weekly. */
    const val MAX_PERIODS_PER_YEAR = 53

    /**
     * The widest a period may be. A report refuses a window wider than a fiscal year and a day, so
     * a longer period could be closed and could never be reported.
     */
    const val MAX_PERIOD_DAYS = 366

    /**
     * The widest a year may be (COA-17): the 53-week year of a week pattern, 371 days, the longest
     * any layout generates (a calendar-month year is at most 366). A year's periods are each
     * bounded by [MAX_PERIOD_DAYS] and their count by [MAX_PERIODS_PER_YEAR], but not their sum,
     * so without this an explicit layout or a caller-bounded year could span decades. The least is
     * one day: a short stub or transition year is legitimate, and an inverted year is
     * [CALENDAR_BOUNDS].
     */
    const val MAX_YEAR_DAYS = 371

    /** The longest period name the calendar stores. */
    const val MAX_PERIOD_NAME_LENGTH = 100

    /** The first and last year a calendar-month layout may start in; a guard against a typo. */
    val SUPPORTED_YEARS: IntRange = 1900..2200

    private const val DAYS_PER_WEEK = 7L
    private const val MONTHS_PER_YEAR = 12

    /** Plans a year from [layout]; [yearCode] names the periods of the layouts that do not. */
    fun plan(
        yearCode: String,
        layout: FiscalYearLayout,
    ): FiscalYearPlan =
        when (layout) {
            is FiscalYearLayout.CalendarMonths -> calendarMonths(layout)
            is FiscalYearLayout.WeekPattern -> weekPattern(yearCode, layout)
            is FiscalYearLayout.Explicit -> explicit(yearCode, layout)
        }.also { PeriodRules.requireYearLength(it.startDate, it.endDate) }

    /**
     * Refuses a year's caller-supplied bounds (`FiscalCalendarService.createYear`): inverted
     * ([CALENDAR_BOUNDS]) or wider than [MAX_YEAR_DAYS] ([YEAR_TOO_LONG]). A planned year is
     * bounded by [plan] itself.
     */
    fun requireYearBounds(
        start: LocalDate,
        end: LocalDate,
    ) {
        PeriodRules.requireOrdered(start, end)
        PeriodRules.requireYearLength(start, end)
    }

    private fun calendarMonths(layout: FiscalYearLayout.CalendarMonths): FiscalYearPlan {
        if (layout.startYear !in SUPPORTED_YEARS) {
            throw InvalidOperationException(
                code = CALENDAR_BOUNDS,
                safeDetail =
                    "A fiscal year may start between ${SUPPORTED_YEARS.first} and " +
                        "${SUPPORTED_YEARS.last}.",
            )
        }
        val first = YearMonth.of(layout.startYear, layout.startMonth)
        val periods =
            (0 until MONTHS_PER_YEAR).map { offset ->
                val month = first.plusMonths(offset.toLong())
                PlannedPeriod(
                    number = offset + 1,
                    name = "${monthName(month.month)} ${month.year}",
                    startDate = month.atDay(1),
                    endDate = month.atEndOfMonth(),
                )
            }
        return FiscalYearPlan(periods.first().startDate, periods.last().endDate, periods)
    }

    private fun weekPattern(
        yearCode: String,
        layout: FiscalYearLayout.WeekPattern,
    ): FiscalYearPlan {
        val weeks = layout.pattern.weeksPerPeriod.toMutableList()
        if (layout.fiftyThirdWeek) {
            weeks[weeks.lastIndex] = weeks.last() + 1
        }
        var cursor = layout.startDate
        val periods =
            weeks.mapIndexed { index, length ->
                val end = cursor.plusDays(length * DAYS_PER_WEEK - 1)
                PlannedPeriod(index + 1, "$yearCode P${index + 1}", cursor, end).also {
                    cursor = end.plusDays(1)
                }
            }
        return FiscalYearPlan(periods.first().startDate, periods.last().endDate, periods)
    }

    private fun explicit(
        yearCode: String,
        layout: FiscalYearLayout.Explicit,
    ): FiscalYearPlan {
        if (layout.periods.isEmpty() || layout.periods.size > MAX_PERIODS_PER_YEAR) {
            throw InvalidOperationException(
                code = PERIOD_COUNT_INVALID,
                safeDetail =
                    "A fiscal year is divided into between 1 and $MAX_PERIODS_PER_YEAR periods.",
            )
        }
        val periods =
            layout.periods.mapIndexed { index, supplied ->
                PlannedPeriod(
                    number = index + 1,
                    name = supplied.name ?: "$yearCode P${index + 1}",
                    startDate = supplied.startDate,
                    endDate = supplied.endDate,
                )
            }
        periods.forEach { PeriodRules.require(it.startDate, it.endDate, it.name) }
        for ((earlier, later) in periods.zipWithNext()) {
            if (later.startDate != earlier.endDate.plusDays(1)) {
                throw InvalidOperationException(
                    code = PERIOD_NOT_CONTIGUOUS,
                    safeDetail =
                        "Period ${later.number} must begin the day after period " +
                            "${earlier.number} ends.",
                )
            }
        }
        return FiscalYearPlan(periods.first().startDate, periods.last().endDate, periods)
    }

    private fun monthName(month: Month): String =
        month.getDisplayName(TextStyle.FULL, Locale.ENGLISH)
}

/** The rules every period obeys, whichever way it came into being. */
internal object PeriodRules {
    /** A period must end no earlier than it starts, span a reportable length and be named. */
    fun require(
        start: LocalDate,
        end: LocalDate,
        name: String,
    ) {
        requireOrdered(start, end)
        requireLength(start, end)
        requireName(name)
    }

    /** A period (or year) that ends before it starts. */
    fun requireOrdered(
        start: LocalDate,
        end: LocalDate,
    ) {
        if (end < start) {
            throw InvalidOperationException(
                code = FiscalCalendarPlanner.CALENDAR_BOUNDS,
                safeDetail = "A fiscal year or period cannot end before it starts.",
            )
        }
    }

    /** A period spanning more days than a report can cover. */
    fun requireLength(
        start: LocalDate,
        end: LocalDate,
    ) {
        val longest = FiscalCalendarPlanner.MAX_PERIOD_DAYS
        if (end.toEpochDay() - start.toEpochDay() + 1 > longest) {
            throw InvalidOperationException(
                code = FiscalCalendarPlanner.PERIOD_TOO_LONG,
                safeDetail = "A fiscal period may span at most $longest days.",
            )
        }
    }

    /** A year (its first to its last day, both included) wider than the 53-week year. */
    fun requireYearLength(
        start: LocalDate,
        end: LocalDate,
    ) {
        val longest = FiscalCalendarPlanner.MAX_YEAR_DAYS
        if (end.toEpochDay() - start.toEpochDay() + 1 > longest) {
            throw InvalidOperationException(
                code = FiscalCalendarPlanner.YEAR_TOO_LONG,
                safeDetail = "A fiscal year may span at most $longest days.",
            )
        }
    }

    /** A blank or over-long name. */
    fun requireName(name: String) {
        val longest = FiscalCalendarPlanner.MAX_PERIOD_NAME_LENGTH
        if (name.isBlank() || name.length > longest) {
            throw InvalidOperationException(
                code = FiscalCalendarPlanner.PERIOD_NAME_INVALID,
                safeDetail = "A fiscal period name is 1 to $longest characters.",
            )
        }
    }
}

/**
 * Appending a period to a year that is not yet fully divided (#363). A year is tiled from its first
 * day forward, one period after another, which is what keeps a partially tiled year gapless: an
 * appended period can neither leave a hole nor sit inside one.
 */
object FiscalYearTiling {
    /**
     * The slot the next period appended to a year must fill, or null when the year is fully tiled.
     *
     * [lastNumber] and [lastEnd] describe the year's latest period, both null for a year with none.
     */
    fun nextSlot(
        yearStart: LocalDate,
        yearEnd: LocalDate,
        lastNumber: Int?,
        lastEnd: LocalDate?,
    ): NextPeriodSlot? {
        val start = lastEnd?.plusDays(1) ?: yearStart
        return if (start.isAfter(yearEnd)) null else NextPeriodSlot((lastNumber ?: 0) + 1, start)
    }

    /**
     * Refuses a period that is not the next one of its year: it must carry the next number, begin
     * on the slot's first day and lie inside the year, and it may not be the one after the
     * [FiscalCalendarPlanner.MAX_PERIODS_PER_YEAR]th, so a year built by appending holds no more
     * periods than a year built from a layout, and one the year's reads can always list in full.
     */
    fun requireAppendable(
        slot: NextPeriodSlot?,
        yearEnd: LocalDate,
        period: PlannedPeriod,
    ) {
        PeriodRules.requireOrdered(period.startDate, period.endDate)
        requireMatches(slot, period)
        if (slot != null && slot.number > FiscalCalendarPlanner.MAX_PERIODS_PER_YEAR) {
            throw InvalidOperationException(
                code = FiscalCalendarPlanner.PERIOD_COUNT_INVALID,
                safeDetail =
                    "A fiscal year is divided into between 1 and " +
                        "${FiscalCalendarPlanner.MAX_PERIODS_PER_YEAR} periods.",
            )
        }
        if (period.endDate.isAfter(yearEnd)) {
            throw InvalidOperationException(
                code = FiscalCalendarPlanner.PERIOD_OUTSIDE_YEAR,
                safeDetail = "A fiscal period must lie inside its fiscal year.",
            )
        }
        PeriodRules.requireLength(period.startDate, period.endDate)
        PeriodRules.requireName(period.name)
    }

    private fun requireMatches(
        slot: NextPeriodSlot?,
        period: PlannedPeriod,
    ) {
        val detail =
            when {
                slot == null -> {
                    "The fiscal year is already fully divided into periods."
                }

                period.number != slot.number || period.startDate != slot.startDate -> {
                    "The next period of this fiscal year is number ${slot.number}, " +
                        "beginning on ${slot.startDate}."
                }

                else -> {
                    return
                }
            }
        throw InvalidOperationException(
            code = FiscalCalendarPlanner.PERIOD_NOT_CONTIGUOUS,
            safeDetail = detail,
        )
    }
}
