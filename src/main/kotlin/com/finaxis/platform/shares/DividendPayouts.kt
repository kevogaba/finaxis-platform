package com.finaxis.platform.shares

import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.shares.domain.DividendPayoutRoute
import java.math.BigDecimal
import java.util.UUID

/**
 * One member's dividend to pay out. [allocationId] and [attempt] name it for good: it is paid once,
 * and a payment that came back is made again as another attempt.
 */
data class DividendPayment(
    val organisationId: UUID,
    /** Who had the dividend paid out. */
    val actorId: UUID,
    val memberId: UUID,
    /** The share account that earned it; its branch is where the payment is posted. */
    val shareAccountId: UUID,
    val branchId: UUID,
    val allocationId: UUID,
    /** Tells a payment from an earlier one of the same dividend that never reached the member. */
    val attempt: Long,
    /** The share product that earned it. */
    val shareProductId: UUID,
    /** The journal that made the dividend payable. */
    val dividendJournalId: UUID,
    /** What is left after tax and unpaid shares, positive, in the tenant's own currency. */
    val amount: BigDecimal,
    val currencyCode: String,
) {
    override fun toString(): String = "DividendPayment(allocationId=$allocationId)"
}

/**
 * Pays dividends out by one route (#564, ADR 0064 D12). The module that keeps members' savings or
 * the society's cash implements it for its route; until one does, what was to go that way stays
 * payable to the member.
 */
interface DividendPayout {
    /** The route it serves: [DividendPayoutRoute.SAVINGS] or [DividendPayoutRoute.CASH]. */
    val route: DividendPayoutRoute

    /**
     * Pays [payment] in the caller's posting transaction, out of what is payable to members, and
     * returns the receipt. Returns null, having written nothing, when the member cannot be paid
     * this way, such as for want of a savings account.
     */
    fun pay(payment: DividendPayment): PostingReceipt?
}
