package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.web.api.ApiDateFormats
import java.time.LocalDate
import java.time.format.DateTimeParseException

private val YEARS = 1900..9999

/**
 * Reads the date query parameter [name], strict `dd-MM-yyyy`, in a year from 1900 to 9999. The
 * value is never echoed.
 *
 * @throws InvalidRequestException `invalid_parameter` for anything else
 */
internal fun paymentQueryDate(
    name: String,
    raw: String,
): LocalDate {
    val date =
        try {
            LocalDate.parse(raw, ApiDateFormats.DATE)
        } catch (_: DateTimeParseException) {
            null
        }
    return date?.takeIf { it.year in YEARS }
        ?: throw InvalidRequestException(
            "invalid_parameter",
            "The $name parameter must be a date as dd-MM-yyyy, in a year from 1900 to 9999.",
        )
}
