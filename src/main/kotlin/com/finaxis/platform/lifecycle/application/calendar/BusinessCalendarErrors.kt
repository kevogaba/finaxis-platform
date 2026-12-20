package com.finaxis.platform.lifecycle.application.calendar

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.lifecycle.domain.CalendarDateBounds
import java.time.LocalDate

/**
 * Refuses a calendar date outside years 1 to 9999 (`CalendarDateBounds`) as a 422
 * [BusinessCalendarErrors.DATE_OUT_OF_RANGE], before any read or write of the date.
 */
internal fun requireWithinCalendarRange(date: LocalDate) {
    if (!CalendarDateBounds.isWithin(date)) {
        throw InvalidOperationException(
            code = BusinessCalendarErrors.DATE_OUT_OF_RANGE,
            safeDetail = "The date must fall in a year from 1 to 9999.",
        )
    }
}

/**
 * The stable public error codes of the business calendar (#507, ADR 0060). Each code is the
 * machine value of a [com.finaxis.platform.common.application.ApplicationException] whose class
 * and status the comment beside it names; the detail never echoes a date, rate or reason.
 */
object BusinessCalendarErrors {
    /** No business day lies within the 370-day search window (`ConflictException`, 409). */
    const val NO_BUSINESS_DAY = "lifecycle.business_calendar_no_business_day"

    /** The tenant has no business date to act from (`ConflictException`, 409). */
    const val BUSINESS_DATE_MISSING = "lifecycle.business_calendar_business_date_missing"

    /** A closure is proposed for a day that is not after the business date (422). */
    const val CLOSURE_DATE_NOT_FUTURE = "lifecycle.business_calendar_closure_date_not_future"

    /** A PENDING closure already exists for the same scope and date (409). */
    const val CLOSURE_PENDING_EXISTS = "lifecycle.business_calendar_closure_pending_exists"

    /** An APPROVED closure already exists for the same scope and date (409). */
    const val CLOSURE_ALREADY_APPROVED = "lifecycle.business_calendar_closure_already_approved"

    /** The closure is not PENDING, so the act cannot be taken (409). */
    const val CLOSURE_NOT_PENDING = "lifecycle.business_calendar_closure_not_pending"

    /** The closure is not APPROVED, so it cannot be cancelled (409). */
    const val CLOSURE_NOT_APPROVED = "lifecycle.business_calendar_closure_not_approved"

    /** The proposer may not approve, reject or cancel their own closure (403). */
    const val CLOSURE_SELF_DECISION = "lifecycle.business_calendar_closure_self_decision"

    /** Only the proposer may withdraw a closure (403). */
    const val CLOSURE_NOT_PROPOSER = "lifecycle.business_calendar_closure_not_proposer"

    /** A reason is required and was blank (422). */
    const val REASON_REQUIRED = "lifecycle.business_calendar_reason_required"

    /** A reason exceeds 500 code points (422). */
    const val REASON_TOO_LONG = "lifecycle.business_calendar_reason_too_long"

    /** The holiday's market is not a known market code (422). */
    const val MARKET_HOLIDAY_MARKET_INVALID = "lifecycle.market_holiday_market_invalid"

    /** A holiday name or source citation is blank or over its bound (422). */
    const val MARKET_HOLIDAY_TEXT_INVALID = "lifecycle.market_holiday_text_invalid"

    /** A calendar date falls outside years 1 to 9999 (422), see `CalendarDateBounds`. */
    const val DATE_OUT_OF_RANGE = "lifecycle.business_calendar_date_out_of_range"

    /** A holiday is created for a date the market has reached (422). */
    const val MARKET_HOLIDAY_DATE_NOT_FUTURE = "lifecycle.market_holiday_date_not_future"

    /** An ACTIVE holiday already exists for the market and date (409). */
    const val MARKET_HOLIDAY_EXISTS = "lifecycle.market_holiday_exists"

    /** The holiday is not ACTIVE, so it cannot be renamed or cancelled (409). */
    const val MARKET_HOLIDAY_NOT_ACTIVE = "lifecycle.market_holiday_not_active"
}
