package com.finaxis.platform.lending.application.repayment

import com.finaxis.platform.lending.application.accounts.LoanAccountStore
import com.finaxis.platform.lending.application.accounts.LoanMovement
import com.finaxis.platform.lending.application.accounts.LoanMovementService
import com.finaxis.platform.lending.application.accounts.MoveLoanCommand
import com.finaxis.platform.lending.application.accounts.PostedLoanMovement
import com.finaxis.platform.lending.domain.LoanFact
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.LoanPostingEvent
import com.finaxis.platform.lending.domain.LoanReferences
import com.finaxis.platform.lending.domain.RepaymentSource
import org.springframework.stereotype.Component
import java.util.UUID

/** A part of a loan that an offset paid, and the journal that did. */
data class OffsetPart(
    val fact: LoanFact,
    val posted: PostedLoanMovement,
)

/** Moves loans as a [RepaymentPlan] says, inside the caller's posting transaction. */
@Component
class LoanRepaymentPostings(
    private val movements: LoanMovementService,
    private val loans: LoanAccountStore,
) {
    /** Posts the repayment [reference] of [of], whose money is in the receipts clearing account. */
    fun receive(
        of: RepayableLoan,
        plan: RepaymentPlan,
        reference: String,
        actorId: UUID,
    ): LoanMovement {
        charge(of, plan, reference, actorId)
        return movements.move(
            repayment(of, -plan.parts, reference, actorId).copy(
                paidFrom = RepaymentSource.RECEIPT,
                interestAdjustment = plan.interestAdjustment,
                schedule = plan.schedule,
            ),
        )
    }

    /** Clears [of] by the payout [disbursementId] of a new loan, which set the money aside. */
    fun clearByLoan(
        of: RepayableLoan,
        plan: RepaymentPlan,
        disbursementId: UUID,
        actorId: UUID,
    ): LoanMovement {
        val reference = LoanReferences.clearedBy(disbursementId)
        charge(of, plan, reference, actorId)
        return movements.move(
            repayment(of, -plan.parts, reference, actorId).copy(
                event = LoanPostingEvent.LOAN_REPAID_BY_LOAN,
                paidFrom = RepaymentSource.NEW_LOAN,
                interestAdjustment = plan.interestAdjustment,
            ),
        )
    }

    /** Adds the charges that the repayment [reference] of [of] brings with it to the loan. */
    fun charge(
        of: RepayableLoan,
        plan: RepaymentPlan,
        reference: String,
        actorId: UUID,
    ) = plan.charges.forEach {
        movements.move(
            MoveLoanCommand(
                organisationId = of.loan.organisationId,
                actorId = actorId,
                loanId = of.loan.id,
                event = LoanPostingEvent.of(it.charge),
                parts = LoanParts(fees = it.amount),
                reference = LoanReferences.payoffCharge(it.charge.code, reference),
            ),
        )
    }

    /**
     * Records what the approved [offset] paid of [of], which the module of the paying account
     * posted: one repayment for each of [paid].
     */
    fun offset(
        of: RepayableLoan,
        plan: RepaymentPlan,
        offset: PendingLoanOffset,
        paid: List<OffsetPart>,
        actorId: UUID,
    ) {
        // A cent that is rounded up may only be taken off together with its rounding.
        val rounded = paid.firstOrNull { it.fact == LoanFact.INTEREST } ?: paid.last()
        paid.forEach { part ->
            movements.move(
                repayment(
                    of,
                    -plan.parts.only(part.fact),
                    LoanReferences.offset(offset.id, part.fact),
                    actorId,
                ).copy(
                    paidFrom = offset.source,
                    interestAdjustment = plan.interestAdjustment.takeIf { part == rounded },
                    schedule = plan.schedule.takeIf { part == paid.last() },
                    posted = part.posted,
                ),
            )
        }
    }

    /** Undoes [repayment] and the charges it brought with it; returns its undoing. */
    fun undo(
        organisationId: UUID,
        actorId: UUID,
        repayment: LoanMovement,
    ): LoanMovement {
        val undoing =
            movements.reverse(
                organisationId,
                actorId,
                repayment.loanId,
                repayment.sourceReference,
            )
        val loan = checkNotNull(loans.find(organisationId, repayment.loanId))
        loans
            .movementsNamed(loan, LoanReferences.PAYOFF)
            .filter { it.sourceReference.endsWith(":${repayment.sourceReference}") }
            .forEach { movements.reverse(organisationId, actorId, loan.id, it.sourceReference) }
        return undoing
    }

    private fun repayment(
        of: RepayableLoan,
        parts: LoanParts,
        reference: String,
        actorId: UUID,
    ) = MoveLoanCommand(
        organisationId = of.loan.organisationId,
        actorId = actorId,
        loanId = of.loan.id,
        event = LoanPostingEvent.LOAN_REPAID,
        parts = parts,
        reference = reference,
    )
}
