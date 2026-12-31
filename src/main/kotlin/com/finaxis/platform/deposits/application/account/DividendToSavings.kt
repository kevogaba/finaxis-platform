package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.deposits.domain.DepositReferences
import com.finaxis.platform.shares.DividendPayment
import com.finaxis.platform.shares.DividendPayout
import com.finaxis.platform.shares.DividendPayoutRoute
import org.springframework.stereotype.Component

/**
 * Pays a dividend on shares into the member's savings (#594, ADR 0068 N3). It stays payable when
 * [PayableToSavings] finds no account that takes it.
 */
@Component
class DividendToSavings(
    private val savings: PayableToSavings,
) : DividendPayout {
    override val route: DividendPayoutRoute = DividendPayoutRoute.SAVINGS

    override fun pay(payment: DividendPayment): PostingReceipt? =
        savings
            .pay(
                PayableCredit(
                    organisationId = payment.organisationId,
                    actorId = payment.actorId,
                    memberId = payment.memberId,
                    branchId = payment.branchId,
                    amount = payment.amount,
                    currencyCode = payment.currencyCode,
                    payableJournalId = payment.dividendJournalId,
                    origin = PayableOrigin.DIVIDEND,
                    sourceId = payment.allocationId,
                    reference = DepositReferences.dividend(payment.allocationId, payment.attempt),
                ),
            )?.receipt
}
