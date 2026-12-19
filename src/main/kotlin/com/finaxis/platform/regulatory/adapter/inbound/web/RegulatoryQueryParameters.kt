package com.finaxis.platform.regulatory.adapter.inbound.web

import com.finaxis.platform.common.application.InvalidRequestException

/** The error code of a query-string filter that does not parse (#513, decision O). */
internal const val INVALID_PARAMETER = "invalid_parameter"

/** The shape of a `market_code` filter: two upper-case letters (ISO 3166-1 alpha-2). */
private val MARKET_CODE_SHAPE = Regex("[A-Z]{2}")

/**
 * Reads an optional `market_code` filter. An absent filter is null; a present one must be two
 * upper-case letters, or the request is refused with 400 `invalid_parameter` (#513, decision O).
 *
 * @throws InvalidRequestException `invalid_parameter` when the code is not two upper-case letters
 */
internal fun parseMarketCodeParameter(raw: String?): String? {
    if (raw == null) return null
    if (!MARKET_CODE_SHAPE.matches(raw)) {
        throw InvalidRequestException(
            INVALID_PARAMETER,
            "The market_code parameter must be two upper-case letters.",
        )
    }
    return raw
}

/**
 * Reads an optional enum filter by the enum's own names. An absent or empty value is null; an
 * unknown name is refused with 400 `invalid_parameter` naming the accepted values (#513, decision
 * O), as `PlatformMarketHolidayController.parseStatus` does.
 *
 * It takes the values explicitly rather than being `inline` with `reified`: a reified inline body
 * with a lambda compiles to a class whose static initialiser throws, and the platform's class
 * scanning tests load every class in the package.
 *
 * @param raw the query-string value, or null
 * @param parameter the parameter's name, for the message
 * @param values every value of the enum, in declaration order
 * @throws InvalidRequestException `invalid_parameter` when the value is not one of [values]
 */
internal fun <E : Enum<E>> parseEnumParameter(
    raw: String?,
    parameter: String,
    values: List<E>,
): E? {
    if (raw.isNullOrEmpty()) return null
    return values.firstOrNull { it.name == raw }
        ?: throw InvalidRequestException(
            INVALID_PARAMETER,
            "The $parameter parameter must be one of: " +
                values.joinToString(", ") { it.name } + ".",
        )
}
