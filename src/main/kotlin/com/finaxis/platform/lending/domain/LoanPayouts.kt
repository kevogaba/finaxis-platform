package com.finaxis.platform.lending.domain

import java.math.BigDecimal

/** How a loan reaches the member. There is no cash payout (ADR 0069 N13). */
enum class LoanPayoutChannel {
    /** Into their savings with the society. */
    SAVINGS,

    /** A bank transfer. */
    BANK,

    /** A mobile-money transfer. */
    MOBILE_MONEY,

    /** A cheque. */
    CHEQUE,
}

/** Where a payout of a loan stands. */
enum class LoanDisbursementStatus {
    /** The money is with the member or on its way. */
    PAID,

    /** It never reached the member and was taken back off the loan. */
    RETURNED,
}

/** One payout of a loan, whole or a part: the [amount] of it and the [charges] it bears. */
data class LoanDrawdown(
    /** What of the approved amount is paid out. */
    val amount: BigDecimal,
    /** The charges taken from the loan now; never the choice of whoever pays it out. */
    val charges: List<QuotedCharge>,
    /** What of it pays the member's earlier loan off. */
    val cleared: BigDecimal = BigDecimal.ZERO,
) {
    /** What the payout adds to the principal. */
    val gross: BigDecimal get() = amount + sumOf(ChargeTiming.CAPITALISED)

    /** The charges of it, held back or added. */
    val charged: BigDecimal get() = charges.sumOf { it.amount }

    /** What the member gets. */
    val net: BigDecimal get() = gross - charged - cleared

    override fun toString(): String = "LoanDrawdown(charges=${charges.size})"

    private fun sumOf(timing: ChargeTiming): BigDecimal =
        charges.filter { it.charge.timing == timing }.sumOf { it.amount }
}
