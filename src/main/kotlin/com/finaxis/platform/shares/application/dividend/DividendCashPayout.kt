package com.finaxis.platform.shares.application.dividend

import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.common.payments.PayoutDispatcher
import com.finaxis.platform.common.payments.PayoutRequest
import com.finaxis.platform.common.payments.PayoutSource
import com.finaxis.platform.common.payments.ReturnedPayout
import com.finaxis.platform.shares.DividendPayment
import com.finaxis.platform.shares.DividendPayout
import com.finaxis.platform.shares.application.account.ShareLedgerPosting
import com.finaxis.platform.shares.application.product.ShareProductStore
import com.finaxis.platform.shares.domain.DividendPayoutRoute
import org.springframework.stereotype.Component
import java.util.UUID

private const val REFERENCE = "dividend-payout:"

/**
 * Sends a member's dividend to them in money (#583, ADR 0067 M1): it leaves what is payable to
 * members for the payouts clearing account, and payments takes it to the member the way they
 * prefer. A payout is approved there by a second person before any money leaves.
 */
@Component
class DividendCashPayout(
    private val mapping: DividendMapping,
    private val products: ShareProductStore,
    private val ledger: ShareLedgerPosting,
    private val dispatcher: PayoutDispatcher,
) : DividendPayout {
    override val route: DividendPayoutRoute = DividendPayoutRoute.CASH

    override fun pay(payment: DividendPayment): PostingReceipt? {
        val set = mapping.setToPay(payment) ?: return null
        val product =
            checkNotNull(products.find(payment.organisationId, payment.shareProductId))
        val reference = "$REFERENCE${payment.allocationId}:${payment.attempt}"
        val receipt = ledger.dividendPayout(payment, reference, product.shareClass, set)
        dispatcher.dispatch(
            PayoutRequest(
                organisationId = payment.organisationId,
                actorId = payment.actorId,
                sourceModule = ShareLedgerPosting.SOURCE_MODULE,
                sourceReference = reference,
                memberId = payment.memberId,
                branchId = payment.branchId,
                amount = payment.amount,
                currencyCode = payment.currencyCode,
                channel = null,
                sourceJournalId = receipt.journalEntryId,
            ),
        )
        return receipt
    }
}

/**
 * Owes a member their dividend again when it did not reach them (#583). What was withheld from it
 * stays withheld, and the next payout of the dividend pays the rest once more.
 */
@Component
class DividendReturns(
    private val ledger: ShareLedgerPosting,
    private val store: DividendReturnStore,
) : PayoutSource {
    override val sourceModule: String = ShareLedgerPosting.SOURCE_MODULE

    override fun returned(payout: ReturnedPayout) {
        val allocation =
            payout.sourceReference.removePrefix(REFERENCE).substringBeforeLast(':')
        ledger.payoutReturned(
            payout.organisationId,
            payout.branchId,
            payout.sourceJournalId,
            payout.actorId,
        )
        store.returned(
            payout.organisationId,
            UUID.fromString(allocation),
            DividendPayoutRoute.CASH,
            payout.actorId,
        )
    }
}
