package com.finaxis.platform.payments.domain

import java.math.BigDecimal
import java.util.Currency

/** What an amount of money may be in this module's columns (`NUMERIC(23, 6)`). */
object PaymentAmounts {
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
}
