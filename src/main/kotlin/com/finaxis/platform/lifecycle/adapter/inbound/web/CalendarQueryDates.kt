package com.finaxis.platform.lifecycle.adapter.inbound.web

import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.web.api.ApiDateFormats
import com.finaxis.platform.lifecycle.domain.CalendarDateBounds
import java.time.LocalDate
import java.time.format.DateTimeParseException

/** The error code of a malformed query parameter, as the other listings answer it. */
internal const val INVALID_PARAMETER = "invalid_parameter"

/**
 * Parses an optional calendar date query parameter in the one public format, strict
 * `dd-MM-yyyy` ([ApiDateFormats.DATE]); an ISO date is refused. A null or empty value is absent.
 * Anything else, including a year outside [CalendarDateBounds] (1 to 9999, which PostgreSQL would
 * otherwise refuse with a 500), is a 400 `invalid_parameter` naming the parameter, and the value
 * is never echoed.
 */
internal fun parseCalendarQueryDate(
    raw: String?,
    name: String,
): LocalDate? {
    if (raw.isNullOrEmpty()) return null
    val date =
        try {
            LocalDate.parse(raw, ApiDateFormats.DATE)
        } catch (ignored: DateTimeParseException) {
            throw InvalidRequestException(
                INVALID_PARAMETER,
                "The $name parameter must be a date as dd-MM-yyyy.",
            )
        }
    if (!CalendarDateBounds.isWithin(date)) {
        throw InvalidRequestException(
            INVALID_PARAMETER,
            "The $name parameter must fall in a year from 1 to 9999.",
        )
    }
    return date
}

/**
 * Refuses a window whose inclusive end falls before its start, as a 400 `invalid_parameter`.
 *
 * The web adapter calls this before the service, and the service repeats the same range check as
 * a backstop. Every calendar route that takes a window calls it, so a reversed window is a 400 on
 * every route that takes one, not a 500 from a route that skips it.
 */
internal fun requireCalendarWindow(
    from: LocalDate?,
    to: LocalDate?,
) {
    if (from != null && to != null && to.isBefore(from)) {
        throw InvalidRequestException(
            INVALID_PARAMETER,
            "The to parameter must fall on or after the from parameter.",
        )
    }
}
