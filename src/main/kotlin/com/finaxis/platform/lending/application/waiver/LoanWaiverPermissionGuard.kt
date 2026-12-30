package com.finaxis.platform.lending.application.waiver

import com.finaxis.platform.lending.LendingBranchVisibility
import com.finaxis.platform.lending.LendingPermissionGuard
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanAccountErrors
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.application.repayment.LoanRepaymentReader
import com.finaxis.platform.lending.application.repayment.RepayableLoan
import com.finaxis.platform.lending.application.unseen
import com.finaxis.platform.lending.domain.LoanStatus
import org.springframework.stereotype.Component
import java.util.UUID

/** How an act on a waiver reaches it: its code at the branch of the loan. */
@Component
class LoanWaiverPermissionGuard(
    private val guard: LendingPermissionGuard,
    private val waivers: LoanWaiverStore,
    private val reader: LoanRepaymentReader,
) {
    /** The running loan [loanId] as it stands today, if [actor] holds [permission] there. */
    fun loan(
        actor: LendingActor,
        loanId: UUID,
        permission: String,
    ): RepayableLoan {
        val visibility = visibility(actor, permission)
        return reader
            .find(actor.organisationId, loanId)
            ?.takeIf { visibility.covers(it.branchId) }
            ?.let(::standing)
            ?: throw unseen(visibility)
    }

    /** The waiver [id] as it was last written, if [actor] holds [permission] at its branch. */
    fun waiver(
        actor: LendingActor,
        id: UUID,
        permission: String,
    ): LoanWaiver {
        val visibility = visibility(actor, permission)
        return waivers
            .find(actor.organisationId, id)
            ?.takeIf { visibility.covers(it.loan.branchId) }
            ?: throw unseen(visibility)
    }

    /** [loan] with what is owed on it today; it has to be running. */
    fun standing(loan: LoanAccount): RepayableLoan {
        if (loan.status != LoanStatus.ACTIVE) {
            conflict(LoanAccountErrors.NOT_ACTIVE, "The loan is closed or cancelled.")
        }
        return reader.of(loan)
    }

    private fun visibility(
        actor: LendingActor,
        permission: String,
    ): LendingBranchVisibility =
        guard.mutationBranchVisibility(actor.actorId, actor.organisationId, permission)
}
