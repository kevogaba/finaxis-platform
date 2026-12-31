package com.finaxis.platform.lending.domain

import java.math.BigDecimal

private const val MAXIMUM_NAME = 200
private const val PERCENT_SCALE = 6
private val HUNDRED = BigDecimal(100)

/** Whether [value] is one of [basis]: a percent, or an amount of [currencyCode]. */
internal fun isValue(
    basis: ChargeBasis,
    value: BigDecimal,
    currencyCode: String,
): Boolean = if (basis == ChargeBasis.PERCENT) isPercent(value) else isAmount(value, currencyCode)

/** Whether [value] is a percent above 0 and up to 100. */
internal fun isPercent(value: BigDecimal): Boolean =
    value.signum() > 0 && value <= HUNDRED && hasPercentScale(value)

/** Whether [value] has no more decimals than a percent may. */
internal fun hasPercentScale(value: BigDecimal): Boolean =
    value.stripTrailingZeros().scale() <= PERCENT_SCALE

/** Whether [value] is an amount of [currencyCode] above zero. */
internal fun isAmount(
    value: BigDecimal,
    currencyCode: String,
): Boolean = value.signum() > 0 && LoanAmounts.fits(value, currencyCode)

/** Whether [text] is a name a term may have. */
internal fun isName(text: String): Boolean =
    text.isNotBlank() && text.codePointCount(0, text.length) <= MAXIMUM_NAME

/** The problem of [field], unless it is [right]. */
internal fun unless(
    right: Boolean,
    field: String,
    detail: String,
): TermsProblem? = if (right) null else TermsProblem(detail, field)
