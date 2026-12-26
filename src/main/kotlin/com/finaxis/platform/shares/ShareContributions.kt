package com.finaxis.platform.shares

import com.finaxis.platform.accounting.application.posting.PostingReceipt
import java.math.BigDecimal
import java.util.UUID

/** A member's payment for shares, received by another module such as a receipt or a check-off. */
data class ShareContributionRequest(
    val organisationId: UUID,
    /** Who takes the payment; they need `share_movement.post` at the account's branch. */
    val actorId: UUID,
    val memberId: UUID,
    val shareProductId: UUID,
    /** Positive, in the product's currency, which is the tenant's own. */
    val amount: BigDecimal,
    /** The module that received the money, a lower-case word; it keeps references apart. */
    val sourceModule: String,
    /** The module's own durable name for the payment, up to 100 characters; never a person's. */
    val sourceReference: String,
) {
    override fun toString(): String = "ShareContributionRequest(sourceModule=$sourceModule)"
}

/** What a payment became. */
data class ShareContributionResult(
    val shareAccountId: UUID,
    val shareMovementId: UUID,
    /** The ledger's receipt, `replayed` when the payment had been taken before. */
    val receipt: PostingReceipt,
)

/**
 * Takes payments for shares on behalf of other modules (#555, ADR 0064 W1, D6). It joins the
 * caller's posting transaction (`PostingTransactions`), so the payment and what the caller records
 * of it commit together or not at all. The caller holds no lock of its own yet: the member is
 * locked first (S12).
 */
fun interface ShareContributions {
    /**
     * Records [request] once: a repeat of its module and reference returns the first result. It
     * refuses, among others, a member who is leaving or has left and a payment that takes the
     * member past the ownership cap.
     */
    fun contribute(request: ShareContributionRequest): ShareContributionResult
}
