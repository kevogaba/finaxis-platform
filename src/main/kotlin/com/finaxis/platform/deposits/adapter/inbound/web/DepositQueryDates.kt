package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.web.api.ApiDateFormats
import java.time.LocalDate
import java.time.format.DateTimeParseException

private const val INVALID_PARAMETER = "invalid_parameter"
private val YEARS = 1900..9999

/**
 * Reads the date query parameter [name], strict `dd-MM-yyyy`, in a year from 1900 to 9999. The
 * value is never echoed.
 *
 * @throws InvalidRequestException `invalid_parameter` for anything else
 */
internal fun parseDepositQueryDate(
    raw: String,
    name: String,
): LocalDate {
    val date =
        try {
            LocalDate.parse(raw, ApiDateFormats.DATE)
        } catch (ignored: DateTimeParseException) {
            null
        }
    return date?.takeIf { it.year in YEARS }
        ?: throw InvalidRequestException(
            INVALID_PARAMETER,
            "The $name parameter must be a date as dd-MM-yyyy, in a year from 1900 to 9999.",
        )
}
