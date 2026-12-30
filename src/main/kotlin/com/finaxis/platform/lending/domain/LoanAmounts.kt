package com.finaxis.platform.lending.domain

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Currency

/** What an amount of a loan may be. */
object LoanAmounts {
    private const val MAX_INTEGER_DIGITS = 17

    /** Whether [amount] is not negative and fits the columns and [currencyCode]'s minor unit. */
    fun fits(
        amount: BigDecimal,
        currencyCode: String,
    ): Boolean {
        val plain = amount.stripTrailingZeros()
        return plain.signum() >= 0 &&
            plain.scale() <= Currency.getInstance(currencyCode).defaultFractionDigits &&
            plain.precision() - plain.scale() <= MAX_INTEGER_DIGITS
    }

    /** [amount] at the currency's minor unit; a stored one never needs rounding. */
    fun atMinorUnit(
        amount: BigDecimal,
        currencyCode: String,
    ): BigDecimal = amount.setScale(decimalsOf(currencyCode))

    /** The part of [amount] that can be posted: whole minor units, and nothing below zero. */
    fun postable(
        amount: BigDecimal,
        currencyCode: String,
    ): BigDecimal =
        amount.max(BigDecimal.ZERO).setScale(decimalsOf(currencyCode), RoundingMode.DOWN)

    /** The decimals of the minor unit of [currencyCode]. */
    fun decimalsOf(currencyCode: String): Int =
        Currency.getInstance(currencyCode).defaultFractionDigits
}
