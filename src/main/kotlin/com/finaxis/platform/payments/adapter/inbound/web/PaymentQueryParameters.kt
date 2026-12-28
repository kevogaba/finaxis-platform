package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.web.api.ApiDateFormats
import com.finaxis.platform.payments.adapter.inbound.web.dto.PAYMENT_AMOUNT_PATTERN
import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.Locale

private val YEARS = 1900..9999
private val AMOUNT = Regex(PAYMENT_AMOUNT_PATTERN)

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

/** The number of a receipt or payout as it is stored; one that is none simply finds nothing. */
internal fun paymentQueryNumber(raw: String): String = raw.trim().uppercase(Locale.ROOT)

/**
 * Reads the amount query parameter [name], a plain decimal. The value is never echoed.
 *
 * @throws InvalidRequestException `invalid_parameter` for anything else
 */
internal fun paymentQueryAmount(
    name: String,
    raw: String,
): BigDecimal =
    raw.takeIf(AMOUNT::matches)?.toBigDecimal()
        ?: throw InvalidRequestException(
            "invalid_parameter",
            "The $name parameter must be a decimal amount.",
        )
