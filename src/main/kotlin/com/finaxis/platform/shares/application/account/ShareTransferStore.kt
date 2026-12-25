package com.finaxis.platform.shares.application.account

import com.finaxis.platform.shares.application.product.SharePage
import com.finaxis.platform.shares.domain.ShareRequestStatus
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** The committee's approval of a transfer, as the minutes hold it (ADR 0064 S20). */
data class CommitteeMinute(
    val reference: String,
    val metOn: LocalDate,
) {
    override fun toString(): String = "CommitteeMinute(metOn=$metOn)"
}

/**
 * A request to transfer shares and its decision, with the account they leave. The string form
 * holds no typed text.
 */
data class ShareTransfer(
    val id: UUID,
    val organisationId: UUID,
    val fromAccountId: UUID,
    val fromAccountNumber: String,
    val fromMemberId: UUID,
    /** The branch of the account the shares leave, which decides who sees the transfer. */
    val branchId: UUID,
    val toMemberId: UUID,
    /** The account that received the shares, set by the approval. */
    val toAccountId: UUID?,
    val amount: BigDecimal,
    val currencyCode: String,
    val status: ShareRequestStatus,
    val requestReason: String,
    val minute: CommitteeMinute?,
    val requestedBy: UUID,
    val requestedAt: Instant,
    val decidedBy: UUID?,
    val decidedAt: Instant?,
    val decisionReason: String?,
    val selfApproved: Boolean,
    val rowVersion: Long,
) {
    override fun toString(): String = "ShareTransfer(id=$id, status=$status)"
}

/** A request to record. */
data class NewShareTransfer(
    val from: ShareAccount,
    val toMemberId: UUID,
    val amount: BigDecimal,
    val requestedBy: UUID,
    val reason: String,
) {
    override fun toString(): String = "NewShareTransfer(from=${from.id})"
}

/** What an approval adds to a transfer. */
data class ShareTransferApproval(
    val toAccountId: UUID,
    val minute: CommitteeMinute,
)

/** Persistence port of `share_transfer` (`V103`); every method is scoped to one tenant. */
interface ShareTransferStore {
    /** Inserts a PENDING request. */
    fun insert(transfer: NewShareTransfer): ShareTransfer

    /** The transfer [id], or null. */
    fun find(
        organisationId: UUID,
        id: UUID,
    ): ShareTransfer?

    /** The transfer [id], locked `FOR UPDATE`, or null. */
    fun lock(
        organisationId: UUID,
        id: UUID,
    ): ShareTransfer?

    /** Approves a PENDING transfer; false when it is no longer pending. */
    fun approve(
        transfer: ShareTransfer,
        approval: ShareTransferApproval,
        actorId: UUID,
    ): Boolean

    /** Rejects a PENDING transfer with [reason], or withdraws it without one. */
    fun close(
        transfer: ShareTransfer,
        to: ShareRequestStatus,
        actorId: UUID,
        reason: String?,
    ): Boolean

    /** A page of transfers out of the visible branches (null for all), newest first. */
    fun page(
        organisationId: UUID,
        status: ShareRequestStatus?,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): SharePage<ShareTransfer>
}
