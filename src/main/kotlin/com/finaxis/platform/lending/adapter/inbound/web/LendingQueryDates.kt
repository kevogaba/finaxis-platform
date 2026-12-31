package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.web.api.ApiDateFormats
import java.time.LocalDate
import java.time.format.DateTimeParseException

/** The day in the query parameter [name] of a lending route. */
internal fun lendingQueryDate(
    raw: String,
    name: String,
): LocalDate =
    try {
        LocalDate.parse(raw, ApiDateFormats.DATE)
    } catch (_: DateTimeParseException) {
        throw InvalidRequestException(
            "invalid_parameter",
            "The $name parameter is not a dd-MM-yyyy date.",
        )
    }
