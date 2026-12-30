package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.common.payments.PayoutSource
import com.finaxis.platform.common.payments.ReturnedPayout
import org.springframework.stereotype.Component

/**
 * Puts the money of a withdrawal back into its account when the payout never reached the member
 * (#589, ADR 0068 N8). A failure is recorded by another person than approved the payout, so it
 * asks for no second one here.
 */
@Component
class DepositPayouts(
    private val movements: DepositMovementService,
) : PayoutSource {
    override val sourceModule: String = DepositLedgerPosting.SOURCE_MODULE

    override fun returned(payout: ReturnedPayout) {
        movements.undo(payout.organisationId, payout.actorId, payout.sourceJournalId)
    }
}
