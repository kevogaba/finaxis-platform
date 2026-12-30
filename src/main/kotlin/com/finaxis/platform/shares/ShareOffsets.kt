package com.finaxis.platform.shares

import com.finaxis.platform.accounting.application.posting.PostingReceipt
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** A lender's decision to set a member's shares off against what they owe (ADR 0064 S5). */
data class ShareOffsetRequest(
    val organisationId: UUID,
    /** Who asks; they need `share_offset.request` at the account's branch. */
    val actorId: UUID,
    val shareAccountId: UUID,
    val kind: ShareOffsetKind,
    /** The lender's opaque id of the loan, 1 to 100 characters; never a person's name. */
    val loanReference: String,
    /** Positive, in the product's currency, which is the tenant's own. */
    val amount: BigDecimal,
    /** When the member was told of the set-off. */
    val noticeGivenOn: LocalDate,
    /** The officers who decided on it (SASRA circular 2.d), at least one. */
    val approvingOfficers: Set<UUID>,
    val reason: String?,
) {
    override fun toString(): String = "ShareOffsetRequest(kind=$kind)"
}

/** What an approved offset pays of the loan, as the lender divides it. The parts sum to it. */
data class ShareOffsetDivision(
    val principal: BigDecimal,
    val interest: BigDecimal,
    val fees: BigDecimal,
    /** The branch that keeps the loan, where its receivable is credited. */
    val loanBranchId: UUID,
)

/** An offset that waits for its approval, for the module that divides it. */
data class PendingShareOffset(
    val shareOffsetId: UUID,
    val memberId: UUID,
    val loanReference: String,
    val amount: BigDecimal,
) {
    override fun toString(): String = "PendingShareOffset(shareOffsetId=$shareOffsetId)"
}

/**
 * An approved offset; one receipt for each part of the loan it paid: fees, then interest, then
 * principal, without the parts that are zero.
 */
data class ShareOffsetResult(
    val shareOffsetId: UUID,
    val amount: BigDecimal,
    val receipts: List<PostingReceipt>,
)

/**
 * Sets a member's shares off against their loan for the module that lends (#558, ADR 0064 S5, D9).
 * That module decides; this one checks and posts. Both calls join the caller's posting transaction
 * (`PostingTransactions`), because the loan's own balance moves with the approval. The caller holds
 * no lock of its own yet: the member is locked first (S12).
 *
 * A request is rejected or withdrawn at `/api/v1/share-offsets`, where nothing of the loan moves.
 */
interface ShareOffsets {
    /** Records [request] for a second person to decide, and returns its id. No share moves. */
    fun request(request: ShareOffsetRequest): UUID

    /**
     * The offset [shareOffsetId] while it waits, or null. It checks no permission, which [approve]
     * does.
     */
    fun pending(
        organisationId: UUID,
        shareOffsetId: UUID,
    ): PendingShareOffset?

    /**
     * Approves the pending offset [shareOffsetId], which takes the shares and pays the loan as
     * [division] says. It refuses until the notice the regulatory pack asks for has run out.
     */
    fun approve(
        organisationId: UUID,
        actorId: UUID,
        shareOffsetId: UUID,
        division: ShareOffsetDivision,
    ): ShareOffsetResult
}
