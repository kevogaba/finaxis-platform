package com.finaxis.platform.lending.application.waiver

import com.finaxis.platform.lending.application.accounts.LoanAccountStore
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.repayment.RepayableLoan
import com.finaxis.platform.lending.domain.ChargeRole
import com.finaxis.platform.lending.domain.LoanAmounts
import com.finaxis.platform.lending.domain.LoanMovementType
import com.finaxis.platform.lending.domain.LoanReferences
import com.finaxis.platform.lending.domain.LoanWaiverKind
import org.springframework.stereotype.Component
import java.math.BigDecimal

/** How much of a loan can be waived as it stands. */
@Component
class LoanWaivable(
    private val loans: LoanAccountStore,
) {
    /** Requires the waiver [terms] to be no more than can be waived of [of] now. */
    fun require(
        of: RepayableLoan,
        terms: WaiverTerms,
    ) {
        if (terms.amount > mostOf(of, terms.kind)) {
            conflict(
                LoanWaiverErrors.EXCEEDS_WAIVABLE,
                "This is more than can be waived of that part of the loan.",
            )
        }
    }

    private fun mostOf(
        of: RepayableLoan,
        kind: LoanWaiverKind,
    ): BigDecimal {
        val owed = of.loan.position.owed
        return when (kind) {
            LoanWaiverKind.PENALTY_WAIVER -> {
                owed.penalty
            }

            LoanWaiverKind.FEE_WAIVER -> {
                minOf(owed.fees, chargesOf(of))
            }

            LoanWaiverKind.INTEREST_WAIVER -> {
                LoanAmounts.postable(owed.interest, of.loan.currencyCode)
            }
        }
    }

    /**
     * The charges the loan ever bore besides insurance, less what was waived of them. What the
     * member paid counts towards the insurance first, because the society passes that on.
     */
    private fun chargesOf(of: RepayableLoan): BigDecimal {
        val insurance =
            of.terms.charges
                .filter { it.role == ChargeRole.INSURANCE_PAYABLE }
                .map { it.code }
                .toSet()
        val named =
            loans.movementsNamed(of.loan, LoanReferences.DUE).filter {
                it.sourceReference.substringAfterLast(':') !in insurance
            }
        val payoff =
            loans
                .movementsNamed(of.loan, LoanReferences.PAYOFF)
                .filter { it.sourceReference.split(':')[1] in of.chargesTaken }
        val waived =
            loans
                .movementsNamed(of.loan, LoanReferences.WAIVER)
                .filter { it.type == LoanMovementType.WAIVER }
        val pending = of.pending.filter { it.charge.role != ChargeRole.INSURANCE_PAYABLE }
        return (named + payoff + waived).sumOf { it.parts.fees } + pending.sumOf { it.amount }
    }
}
