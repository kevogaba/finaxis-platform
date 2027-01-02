package com.finaxis.platform.creditrisk.domain

import java.math.BigDecimal
import java.util.Currency

/** How far a guarantee is (`chk_guarantee_status`). */
enum class GuaranteeStatus {
    /** Asked for: it holds nothing yet, whether or not the guarantor agreed. */
    REQUESTED,

    /** It holds the guarantor's money. */
    ACTIVE,

    /** It held money and no longer does. */
    RELEASED,

    /** It ended before it held anything. */
    CANCELLED,
    ;

    /** The statuses in which a guarantee still stands for a loan. */
    companion object {
        /** Asked for, or holding money. */
        val LIVE = setOf(REQUESTED, ACTIVE)
    }
}

/** What changed the sum a guarantee stands for (`chk_guarantee_movement_type`). */
enum class GuaranteeMovementType {
    /** It began to hold the guarantor's money. */
    PLACED,

    /** The loan was repaid in part (#627). */
    REDUCED,

    /** A repayment was undone (#627). */
    RESTORED,

    /** The guarantor paid (#631). */
    CALLED,

    /** It ended. */
    RELEASED,
}

/** What an amount of a guarantee may be. */
object GuaranteeAmounts {
    private const val MAX_INTEGER_DIGITS = 17

    /** Whether [amount] is above zero and fits the columns and [currencyCode]'s minor unit. */
    fun fits(
        amount: BigDecimal,
        currencyCode: String,
    ): Boolean {
        val plain = amount.stripTrailingZeros()
        return plain.signum() > 0 &&
            plain.scale() <= decimalsOf(currencyCode) &&
            plain.precision() - plain.scale() <= MAX_INTEGER_DIGITS
    }

    /** [amount] at the currency's minor unit; a stored one never needs rounding. */
    fun atMinorUnit(
        amount: BigDecimal,
        currencyCode: String,
    ): BigDecimal = amount.setScale(decimalsOf(currencyCode))

    private fun decimalsOf(currencyCode: String): Int =
        Currency.getInstance(currencyCode).defaultFractionDigits
}
