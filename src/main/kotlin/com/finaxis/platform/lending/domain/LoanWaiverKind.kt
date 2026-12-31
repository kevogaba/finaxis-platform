package com.finaxis.platform.lending.domain

import java.math.BigDecimal

/** What a waiver takes off a loan (ADR 0069 N10). Principal is never waived. */
enum class LoanWaiverKind(
    /** What it posts. */
    val event: LoanPostingEvent,
) {
    /** Penalties for being late. */
    PENALTY_WAIVER(LoanPostingEvent.LOAN_PENALTY_WAIVED),

    /** Charges, but no insurance: that is owed to the insurer. */
    FEE_WAIVER(LoanPostingEvent.LOAN_FEE_WAIVED),

    /** Interest that was earned. */
    INTEREST_WAIVER(LoanPostingEvent.LOAN_INTEREST_WAIVED),
    ;

    /** What waiving [amount] does to the parts of the debt. */
    fun partsOf(amount: BigDecimal): LoanParts =
        when (this) {
            PENALTY_WAIVER -> LoanParts(penalty = amount.negate())
            FEE_WAIVER -> LoanParts(fees = amount.negate())
            INTEREST_WAIVER -> LoanParts(interest = amount.negate())
        }
}
