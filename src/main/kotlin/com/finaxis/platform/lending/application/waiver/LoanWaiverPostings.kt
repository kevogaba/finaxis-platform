package com.finaxis.platform.lending.application.waiver

import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanMovement
import com.finaxis.platform.lending.application.accounts.LoanMovementService
import com.finaxis.platform.lending.application.accounts.MoveLoanCommand
import com.finaxis.platform.lending.domain.LoanAmounts
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.LoanReferences
import com.finaxis.platform.member.MemberStandings
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/** Takes approved waivers off loans, inside the caller's posting transaction. */
@Component
class LoanWaiverPostings(
    private val access: LoanWaiverPermissionGuard,
    private val waivable: LoanWaivable,
    private val movements: LoanMovementService,
    private val standings: MemberStandings,
) {
    /** Holds the borrower, which comes before the waiver and the loan (N16). */
    fun holdMember(waiver: LoanWaiver) {
        standings.lockForAct(waiver.organisationId, waiver.loan.memberId)
    }

    /**
     * Takes [waiver] off its loan if there is still as much to waive. One that leaves nothing owed
     * closes the loan, and a part of a cent of interest that is left goes with it.
     */
    fun waive(
        waiver: LoanWaiver,
        actorId: UUID,
    ): LoanMovement {
        val loan =
            checkNotNull(movements.hold(waiver.organisationId, waiver.loan.id, actorId))
        waivable.require(access.standing(loan), waiver.terms)
        val parts = waiver.terms.kind.partsOf(waiver.terms.amount)
        return movements.move(
            MoveLoanCommand(
                organisationId = waiver.organisationId,
                actorId = actorId,
                loanId = loan.id,
                event = waiver.terms.kind.event,
                parts = parts,
                reference = LoanReferences.waiver(waiver.id),
                interestAdjustment = restOf(loan, parts),
            ),
        )
    }

    /** What takes away the part of a cent that is all [parts] leave on [loan]; null otherwise. */
    private fun restOf(
        loan: LoanAccount,
        parts: LoanParts,
    ): BigDecimal? {
        val left = loan.position.owed + parts
        val onlyInterest = left.total.compareTo(left.interest) == 0
        val whole = LoanAmounts.postable(left.interest, loan.currencyCode)
        return left.interest
            .takeIf { onlyInterest && it.signum() > 0 && whole.signum() == 0 }
            ?.negate()
    }
}
