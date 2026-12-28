package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.common.payments.PayoutSource
import com.finaxis.platform.common.payments.ReturnedPayout
import com.finaxis.platform.deposits.application.declaration.DeclaredInterestReturns
import com.finaxis.platform.deposits.domain.DepositReferences
import org.springframework.stereotype.Component

/**
 * Puts the money of a withdrawal back into its account when the payout never reached the member
 * (#589, ADR 0068 N8), or owes them their declared interest again (N6). A failure is recorded by
 * another person than approved the payout, so it asks for no second one here.
 */
@Component
class DepositPayouts(
    private val movements: DepositMovementService,
    private val declared: DeclaredInterestReturns,
    private val withdrawals: WithdrawalStore,
) : PayoutSource {
    override val sourceModule: String = DepositLedgerPosting.SOURCE_MODULE

    override fun returned(payout: ReturnedPayout) {
        val share = DepositReferences.shareOf(payout.sourceReference)
        if (share == null) {
            val withdrawal =
                checkNotNull(DepositReferences.withdrawalOf(payout.sourceReference)) {
                    "The payout is of no withdrawal and of no declared interest."
                }
            withdrawals.markReturned(payout.organisationId, withdrawal, payout.actorId)
            val undone =
                movements.undo(payout.organisationId, payout.actorId, payout.sourceJournalId)
            // The member got no money, so the withdrawal costs them nothing.
            movements.returnCharge(
                payout.organisationId,
                payout.actorId,
                undone.depositAccountId,
                DepositReferences.withdrawalCharge(withdrawal),
            )
        } else {
            declared.returned(payout, share)
        }
    }
}
