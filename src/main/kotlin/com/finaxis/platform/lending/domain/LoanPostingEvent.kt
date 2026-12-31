package com.finaxis.platform.lending.domain

import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.AccountRole.CLEARING
import com.finaxis.platform.accounting.domain.AccountRole.FEES
import com.finaxis.platform.accounting.domain.AccountRole.FEES_RECEIVABLE
import com.finaxis.platform.accounting.domain.AccountRole.INSURANCE_PAYABLE
import com.finaxis.platform.accounting.domain.AccountRole.INTEREST_INCOME
import com.finaxis.platform.accounting.domain.AccountRole.INTEREST_RECEIVABLE
import com.finaxis.platform.accounting.domain.AccountRole.MEMBER_PAYABLE
import com.finaxis.platform.accounting.domain.AccountRole.PAYOUTS_CLEARING
import com.finaxis.platform.accounting.domain.AccountRole.PENALTY_INCOME
import com.finaxis.platform.accounting.domain.AccountRole.PRINCIPAL

private val OWED = setOf(PRINCIPAL, INTEREST_RECEIVABLE, FEES_RECEIVABLE)

/** The part of the debt that an account of [role] holds; null for the society's own accounts. */
private fun factOf(role: AccountRole): LoanFact? =
    when (role) {
        PRINCIPAL -> LoanFact.PRINCIPAL
        INTEREST_RECEIVABLE -> LoanFact.INTEREST
        FEES_RECEIVABLE -> LoanFact.FEES
        else -> null
    }

/** What a rule posts for one event: the amount of [fact], from [debit] to [credit]. */
data class LoanLeg(
    val fact: LoanFact,
    val debit: AccountRole,
    val credit: AccountRole,
)

/**
 * What a loan posts, and the roles its rule debits and credits (ADR 0069 N9). A tenant writes one
 * rule for each event, and the mapping set of the product's version names the accounts.
 */
enum class LoanPostingEvent(
    /** The roles debited. */
    val debits: Set<AccountRole>,
    /** The roles credited. */
    val credits: Set<AccountRole>,
    /** The kind of movement it makes of a loan; null for the daily interest, which is none. */
    val movement: LoanMovementType?,
) {
    /** A loan is on its way to the member. */
    LOAN_PAID_OUT(
        setOf(PRINCIPAL),
        setOf(PAYOUTS_CLEARING),
        movement = LoanMovementType.DISBURSEMENT,
    ),

    /** A loan is paid into the member's savings. */
    LOAN_PAID_TO_SAVINGS(
        setOf(PRINCIPAL),
        setOf(MEMBER_PAYABLE),
        movement = LoanMovementType.DISBURSEMENT,
    ),

    /** A charge is held back from a loan or added to it. */
    LOAN_CHARGE_FROM_LOAN(
        setOf(PRINCIPAL),
        setOf(FEES),
        movement = LoanMovementType.CHARGE,
    ),

    /** An insurer's premium is held back from a loan or added to it. */
    LOAN_INSURANCE_FROM_LOAN(
        setOf(PRINCIPAL),
        setOf(INSURANCE_PAYABLE),
        movement = LoanMovementType.CHARGE,
    ),

    /** Loans earned interest for a day. */
    LOAN_INTEREST_ACCRUED(
        setOf(INTEREST_RECEIVABLE),
        setOf(INTEREST_INCOME),
        movement = null,
    ),

    /** A charge is due with an instalment or a clearance. */
    LOAN_CHARGE_DUE(
        setOf(FEES_RECEIVABLE),
        setOf(FEES),
        movement = LoanMovementType.FEE,
    ),

    /** An insurer's premium is due with an instalment. */
    LOAN_INSURANCE_DUE(
        setOf(FEES_RECEIVABLE),
        setOf(INSURANCE_PAYABLE),
        movement = LoanMovementType.FEE,
    ),

    /** An instalment is late and costs a penalty. */
    LOAN_PENALTY(
        setOf(FEES_RECEIVABLE),
        setOf(PENALTY_INCOME),
        movement = LoanMovementType.PENALTY,
    ),

    /** A member pays on their loan. */
    LOAN_REPAID(
        setOf(CLEARING),
        OWED,
        movement = LoanMovementType.REPAYMENT,
    ),

    /** A new loan sets money aside to clear an earlier one. */
    LOAN_REFINANCED(
        setOf(PRINCIPAL),
        setOf(MEMBER_PAYABLE),
        movement = LoanMovementType.DISBURSEMENT,
    ),

    /** What a new loan set aside clears the earlier one. */
    LOAN_REPAID_BY_LOAN(
        setOf(MEMBER_PAYABLE),
        OWED,
        movement = LoanMovementType.REPAYMENT,
    ),

    /** A restructure adds what is overdue to the principal. */
    LOAN_ARREARS_CAPITALISED(
        setOf(PRINCIPAL),
        setOf(INTEREST_RECEIVABLE, FEES_RECEIVABLE),
        movement = LoanMovementType.ARREARS_CAPITALISED,
    ),

    /** Interest is waived. */
    LOAN_INTEREST_WAIVED(
        setOf(INTEREST_INCOME),
        setOf(INTEREST_RECEIVABLE),
        movement = LoanMovementType.WAIVER,
    ),

    /** A charge is waived. */
    LOAN_FEE_WAIVED(
        setOf(FEES),
        setOf(FEES_RECEIVABLE),
        movement = LoanMovementType.WAIVER,
    ),

    /** A penalty is waived. */
    LOAN_PENALTY_WAIVED(
        setOf(PENALTY_INCOME),
        setOf(FEES_RECEIVABLE),
        movement = LoanMovementType.WAIVER,
    ),
    ;

    /**
     * What its rule posts. Each fact is an account the member owes on, so an event that touches
     * several of them, such as a repayment, states an amount for each, zero where it has none.
     */
    val legs: List<LoanLeg> =
        debits.flatMap { debit ->
            credits.map { LoanLeg(checkNotNull(factOf(it) ?: factOf(debit)), debit, it) }
        }

    /** The facts a posting of it states. */
    val facts: Set<LoanFact> get() = legs.mapTo(mutableSetOf()) { it.fact }

    /** The parts of the debt that it may change: what the member owes on their accounts. */
    val touches: Set<LoanFact> get() = (debits + credits).mapNotNullTo(mutableSetOf(), ::factOf)

    /** Which events a product causes. */
    companion object {
        /**
         * The events that loans under [terms] will cause by themselves. The others follow from a
         * later decision (a payout to savings, a restructure, a waiver), which checks its own.
         */
        fun neededBy(terms: LoanTerms): Set<LoanPostingEvent> =
            buildSet {
                add(LOAN_PAID_OUT)
                add(LOAN_REPAID)
                if (terms.interest.annualRate.signum() > 0) add(LOAN_INTEREST_ACCRUED)
                if (terms.penalty != null) add(LOAN_PENALTY)
                if (terms.topUpAllowed) {
                    add(LOAN_REFINANCED)
                    add(LOAN_REPAID_BY_LOAN)
                }
                terms.charges.mapTo(this, ::of)
            }

        /** What posts [charge]. */
        fun of(charge: LoanCharge): LoanPostingEvent =
            when {
                charge.role == ChargeRole.FEES && charge.timing.fromLoan -> LOAN_CHARGE_FROM_LOAN
                charge.role == ChargeRole.FEES -> LOAN_CHARGE_DUE
                charge.timing.fromLoan -> LOAN_INSURANCE_FROM_LOAN
                else -> LOAN_INSURANCE_DUE
            }
    }
}
