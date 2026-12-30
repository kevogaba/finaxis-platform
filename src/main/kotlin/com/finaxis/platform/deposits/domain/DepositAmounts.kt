package com.finaxis.platform.deposits.domain

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Currency

/** What an amount of deposits may be. */
object DepositAmounts {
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
    ): BigDecimal = amount.setScale(Currency.getInstance(currencyCode).defaultFractionDigits)

    /** The part of [amount] that can be posted: whole minor units, and nothing below zero. */
    fun postable(
        amount: BigDecimal,
        currencyCode: String,
    ): BigDecimal =
        amount
            .max(BigDecimal.ZERO)
            .setScale(
                Currency.getInstance(currencyCode).defaultFractionDigits,
                RoundingMode.DOWN,
            )

    /** The smallest amount of [currencyCode] that can be posted. */
    fun minorUnit(currencyCode: String): BigDecimal =
        BigDecimal.ONE.movePointLeft(Currency.getInstance(currencyCode).defaultFractionDigits)

    /** [percent] of [amount] at the currency's minor unit, rounded half up as a tax is. */
    fun percentOf(
        amount: BigDecimal,
        percent: BigDecimal,
        currencyCode: String,
    ): BigDecimal =
        (amount * percent).movePointLeft(2).setScale(
            Currency.getInstance(currencyCode).defaultFractionDigits,
            RoundingMode.HALF_UP,
        )
}
