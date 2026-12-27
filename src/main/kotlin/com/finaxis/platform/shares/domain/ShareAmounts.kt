package com.finaxis.platform.shares.domain

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Currency

/** What an amount of share capital may be (ADR 0064 S2). */
object ShareAmounts {
    private const val MAX_INTEGER_DIGITS = 17
    private val PERCENT = BigDecimal(100)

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
    ): BigDecimal = amount.setScale(Currency.getInstance(currencyCode).defaultFractionDigits)

    /** Whether [holding] is at most [percent] of [total]; both are after the movement. */
    fun withinCap(
        holding: BigDecimal,
        total: BigDecimal,
        percent: BigDecimal,
    ): Boolean = holding * PERCENT <= total * percent

    /** The whole shares [paid] buys at [parValue]; an unfinished share does not count. */
    fun fullShares(
        paid: BigDecimal,
        parValue: BigDecimal,
    ): Long = paid.divide(parValue, 0, RoundingMode.DOWN).longValueExact()

    /** One of [parts] equal parts of [amount], rounded up to the currency's minor unit. */
    fun shareOf(
        amount: BigDecimal,
        parts: Long,
        currencyCode: String,
    ): BigDecimal {
        val digits = Currency.getInstance(currencyCode).defaultFractionDigits
        return amount.divide(BigDecimal(parts), digits, RoundingMode.CEILING)
    }

    /** [percent] of [amount], rounded up to the currency's minor unit so that it is never less. */
    fun partOf(
        amount: BigDecimal,
        percent: BigDecimal,
        currencyCode: String,
    ): BigDecimal {
        val digits = Currency.getInstance(currencyCode).defaultFractionDigits
        return (amount * percent).divide(PERCENT, digits, RoundingMode.CEILING)
    }
}
