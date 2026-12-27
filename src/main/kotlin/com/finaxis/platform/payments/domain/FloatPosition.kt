package com.finaxis.platform.payments.domain

import java.math.BigDecimal

/** Where the balance of an account stands against the limits it was given. */
enum class FloatPosition {
    /** Below its minimum: it needs money. */
    BELOW,

    /** Between its limits, or it has none. */
    WITHIN,

    /** Above its maximum: money should go to the bank. */
    ABOVE,
    ;

    /** How a balance is judged. */
    companion object {
        /** The position of [balance]; a null limit does not bind. */
        fun of(
            balance: BigDecimal,
            minimum: BigDecimal?,
            maximum: BigDecimal?,
        ): FloatPosition =
            when {
                minimum != null && balance < minimum -> BELOW
                maximum != null && balance > maximum -> ABOVE
                else -> WITHIN
            }
    }
}
