package com.finaxis.platform.common.payments

import java.math.BigDecimal
import java.util.UUID

/** How money reaches a member (ADR 0067 M4). */
enum class PayoutChannel {
    /** Notes over the counter. */
    CASH,

    /** A bank transfer. */
    BANK,

    /** A mobile-money transfer. */
    MOBILE_MONEY,

    /** A cheque. */
    CHEQUE,
}

/**
 * Money a product owes a member and has already moved to the payouts clearing account, in
 * [branchId], with the journal [sourceJournalId]. [toString] shows no amount.
 */
data class PayoutRequest(
    val organisationId: UUID,
    /** Who authorised it. */
    val actorId: UUID,
    /** The product's own name, the `sourceModule` of its postings. */
    val sourceModule: String,
    /** The product's durable name for this payout, 1 to 200 characters, never a person's. */
    val sourceReference: String,
    val memberId: UUID,
    val branchId: UUID,
    val amount: BigDecimal,
    val currencyCode: String,
    /** Null for the way the member prefers, which is cash until they have an account. */
    val channel: PayoutChannel?,
    val sourceJournalId: UUID,
    /**
     * Whether cash is paid without an approval of the payout itself: a teller pays it within their
     * own limit, and above it, or without one, a second person approves the act at the till.
     */
    val tellerDecides: Boolean = false,
    /**
     * The nominee who gets the money of a member who died, by the id of their record; null when it
     * is the member's own. A nominee is paid over the counter or by a cheque, and in cash when
     * [channel] is null.
     */
    val nomineeId: UUID? = null,
) {
    override fun toString(): String =
        "PayoutRequest(sourceModule=$sourceModule, sourceReference=$sourceReference)"
}

/** What payments calls a payout it was asked for. */
data class PayoutTicket(
    val payoutId: UUID,
    /** The short number shown to staff and written in the payment file. */
    val payoutNumber: String,
    val channel: PayoutChannel,
)

/**
 * How a product has a member paid (#572, ADR 0067 M1). It runs in the product's posting
 * transaction, with the member locked, and trusts its caller: it checks no permission.
 */
fun interface PayoutDispatcher {
    /**
     * Takes on [request] once: a repeat of its source reference with the same facts answers as the
     * first did, and with others it is refused as a conflict.
     */
    fun dispatch(request: PayoutRequest): PayoutTicket
}

/** A payout that did not reach the member and never will. */
data class ReturnedPayout(
    val organisationId: UUID,
    /** Who recorded that, who is not the person who approved paying it. */
    val actorId: UUID,
    /** [PayoutRequest.sourceReference]. */
    val sourceReference: String,
    val memberId: UUID,
    /** [PayoutRequest.branchId]. */
    val branchId: UUID,
    /** [PayoutRequest.sourceJournalId], whose money is back in the payouts clearing account. */
    val sourceJournalId: UUID,
)

/**
 * The product behind a payout, which owes the money again when the payout fails or is cancelled. A
 * product that calls [PayoutDispatcher] declares one bean.
 */
interface PayoutSource {
    /** The [PayoutRequest.sourceModule] it answers for. */
    val sourceModule: String

    /** How its payouts may be paid. Staff never choose another way for one that waits. */
    val channels: Set<PayoutChannel> get() = PayoutChannel.entries.toSet()

    /**
     * Called once for a payout, in the transaction that ends it, with the member locked and under
     * a context for the payout's own branch. The product reverses its posting there; an exception
     * leaves the payout as it was.
     */
    fun returned(payout: ReturnedPayout)
}
