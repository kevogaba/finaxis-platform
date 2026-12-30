package com.finaxis.platform.lending.application.repayment

import com.finaxis.platform.lending.LendingPermissionGuard
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanAccountErrors
import com.finaxis.platform.lending.application.accounts.LoanMovementService
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.application.unseen
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.domain.LoanStatus
import com.finaxis.platform.member.MemberStandings
import org.springframework.stereotype.Component
import java.util.UUID

/** How paying a loan from the borrower's own accounts reaches it: `loan.offset` at its branch. */
@Component
class LoanOffsetPermissionGuard(
    private val guard: LendingPermissionGuard,
    private val reader: LoanRepaymentReader,
    private val movements: LoanMovementService,
    private val standings: MemberStandings,
) {
    /** The running loan [loanId] as it stands, if [actor] may ask for this. */
    fun read(
        actor: LendingActor,
        loanId: UUID,
    ): RepayableLoan = reader.of(requireRunning(find(actor, loanId)))

    /** The same, held for an approval: the member first, then the loan (N16). */
    fun hold(
        actor: LendingActor,
        loanId: UUID,
    ): RepayableLoan {
        val seen = find(actor, loanId)
        standings.lockForAct(actor.organisationId, seen.memberId)
        val held = checkNotNull(movements.hold(actor.organisationId, loanId, actor.actorId))
        return reader.of(requireRunning(held))
    }

    private fun find(
        actor: LendingActor,
        loanId: UUID,
    ): LoanAccount {
        val visibility =
            guard.mutationBranchVisibility(
                actor.actorId,
                actor.organisationId,
                LendingPermissions.LOAN_OFFSET,
            )
        return reader
            .find(actor.organisationId, loanId)
            ?.takeIf { visibility.covers(it.branchId) }
            ?: throw unseen(visibility)
    }

    private fun requireRunning(loan: LoanAccount): LoanAccount {
        if (loan.status != LoanStatus.ACTIVE) {
            conflict(LoanAccountErrors.NOT_ACTIVE, "The loan is closed or cancelled.")
        }
        return loan
    }
}
