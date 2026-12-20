package com.finaxis.platform.lifecycle.domain

import java.time.DayOfWeek
import java.time.LocalDate

/** A market holiday's status (ADR 0060 Q7). */
enum class MarketHolidayStatus { ACTIVE, CANCELLED }

/** A closure's status (ADR 0060 Q8; `V62`'s `chk_business_calendar_closure_status`). */
enum class ClosureStatus { PENDING, APPROVED, REJECTED, WITHDRAWN, CANCELLED }

/** The calendar permission codes (`V62`). */
object BusinessCalendarPermissions {
    /** Creates, renames and cancels market public holidays on the platform (`PLATFORM` scope). */
    const val MARKET_HOLIDAY_MANAGE = "market_holiday.manage"

    /** Reads the calendar: holidays, closures and the business-day answers. */
    const val VIEW = "business_calendar.view"

    /** Proposes a tenant or branch closure, and withdraws one's own pending proposal. */
    const val PROPOSE = "business_calendar.propose"

    /** Approves, rejects or cancels a closure proposed by someone else. */
    const val APPROVE = "business_calendar.approve"
}

/** Audit actions and resource types of the calendar (decision L). */
object BusinessCalendarAuditActions {
    const val CLOSURE_PROPOSE = "business_calendar.closure_propose"
    const val CLOSURE_APPROVE = "business_calendar.closure_approve"
    const val CLOSURE_REJECT = "business_calendar.closure_reject"
    const val CLOSURE_WITHDRAW = "business_calendar.closure_withdraw"
    const val CLOSURE_CANCEL = "business_calendar.closure_cancel"
    const val HOLIDAY_CREATE = "market_holiday.create"
    const val HOLIDAY_RENAME = "market_holiday.rename"
    const val HOLIDAY_CANCEL = "market_holiday.cancel"
    const val CLOSURE_RESOURCE = "BUSINESS_CALENDAR_CLOSURE"
    const val HOLIDAY_RESOURCE = "MARKET_PUBLIC_HOLIDAY"
}

/**
 * The stand-in weekend (decision D, ADR 0060 Q16). `RegulatoryCalendarProfileSource` uses it for a
 * tenant with no regulatory binding on its business date, and for a bound tenant whose version in
 * force omits `weekend_days` (every version 1, before 2027-01-01). Any other tenant reads its
 * weekend from the pack.
 */
object BusinessCalendarDefaults {
    /** Saturday and Sunday: the stand-in weekend, and the value the seeded version 2 carries. */
    val WEEKEND_DAYS: Set<DayOfWeek> = setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)
}

/**
 * Pure business-day arithmetic over a weekend and a set of closed dates (decisions E and F).
 *
 * The rule reads no clock, zone, store or framework: a caller passes the weekend and every closed
 * date it knows of, and the answer is a calendar date. [next] and [previous] search at most
 * [SEARCH_HORIZON_DAYS] days in one direction and return null when no business day lies in that
 * window, so the caller can refuse rather than loop. The start date itself is never returned.
 */
object BusinessDayRule {
    /**
     * How far [next] and [previous] search, in days. A year of closures plus a weekend leaves a
     * business day well inside this; a search that finds none is a data problem, not a loop.
     */
    const val SEARCH_HORIZON_DAYS: Long = 370L

    /**
     * Whether [date] is a business day: its day of the week is not in [weekend] and it is not in
     * [closed].
     */
    fun isBusinessDay(
        date: LocalDate,
        weekend: Set<DayOfWeek>,
        closed: Set<LocalDate>,
    ): Boolean = date.dayOfWeek !in weekend && date !in closed

    /**
     * The first business day strictly after [date] within the forward search window, or null when
     * none lies in it. Refused with [IllegalArgumentException] near the end of the supported range.
     */
    fun next(
        date: LocalDate,
        weekend: Set<DayOfWeek>,
        closed: Set<LocalDate>,
    ): LocalDate? {
        val window = forwardWindow(date)
        return generateSequence(window.start) { day ->
            day.plusDays(1).takeIf { it <= window.endInclusive }
        }.firstOrNull { isBusinessDay(it, weekend, closed) }
    }

    /**
     * The last business day strictly before [date] within the backward search window, or null when
     * none lies in it. Refused with [IllegalArgumentException] near the start of the supported
     * range.
     */
    fun previous(
        date: LocalDate,
        weekend: Set<DayOfWeek>,
        closed: Set<LocalDate>,
    ): LocalDate? {
        val window = backwardWindow(date)
        return generateSequence(window.endInclusive) { day ->
            day.minusDays(1).takeIf { it >= window.start }
        }.firstOrNull { isBusinessDay(it, weekend, closed) }
    }

    /**
     * The window [next] searches: the days after [date], up to [SEARCH_HORIZON_DAYS] of them.
     * Refused with [IllegalArgumentException] when [date] is within the horizon of the largest
     * supported date, so the window never leaves the range.
     */
    fun forwardWindow(date: LocalDate): ClosedRange<LocalDate> {
        require(date.toEpochDay() <= LocalDate.MAX.toEpochDay() - SAFE_MARGIN_DAYS) {
            OUTSIDE_RANGE_MESSAGE
        }
        return date.plusDays(1)..date.plusDays(SEARCH_HORIZON_DAYS)
    }

    /**
     * The window [previous] searches: the days before [date], up to [SEARCH_HORIZON_DAYS] of them.
     * Refused with [IllegalArgumentException] when [date] is within the horizon of the smallest
     * supported date, so the window never leaves the range.
     */
    fun backwardWindow(date: LocalDate): ClosedRange<LocalDate> {
        require(date.toEpochDay() >= LocalDate.MIN.toEpochDay() + SAFE_MARGIN_DAYS) {
            OUTSIDE_RANGE_MESSAGE
        }
        return date.minusDays(SEARCH_HORIZON_DAYS)..date.minusDays(1)
    }

    /**
     * One more than the horizon: a date at least this far from either end is searchable. The walk
     * steps one day past the window end, so the margin is the horizon plus one.
     */
    private const val SAFE_MARGIN_DAYS: Long = SEARCH_HORIZON_DAYS + 1

    /** Fixed text: it names no date, so a refused search never echoes a value. */
    private const val OUTSIDE_RANGE_MESSAGE: String =
        "The date is too close to the end of the supported date range for a business-day search."
}
