package com.finaxis.platform.shares.application.account

import com.finaxis.platform.shares.domain.ShareReversalStatus
import java.time.Instant
import java.util.UUID

/**
 * A request to reverse a movement and its decision, with the account it concerns. The string form
 * holds no typed text.
 */
data class ShareReversal(
    val id: UUID,
    val organisationId: UUID,
    val shareMovementId: UUID,
    val shareAccountId: UUID,
    val accountNumber: String,
    val memberId: UUID,
    val branchId: UUID,
    val status: ShareReversalStatus,
    val requestReason: String,
    val proposedBy: UUID,
    val proposedAt: Instant,
    val decidedBy: UUID?,
    val decidedAt: Instant?,
    val decisionReason: String?,
    val selfApproved: Boolean,
    val rowVersion: Long,
) {
    override fun toString(): String = "ShareReversal(id=$id, status=$status)"
}

/** Persistence port of `share_reversal` (`V102`); every method is scoped to one tenant. */
interface ShareReversalStore {
    /** Inserts a PENDING request of [proposedBy]. */
    fun insert(
        organisationId: UUID,
        movementId: UUID,
        proposedBy: UUID,
        reason: String,
    ): ShareReversal

    /** The request [id], or null. */
    fun find(
        organisationId: UUID,
        id: UUID,
    ): ShareReversal?

    /** The request [id], locked `FOR UPDATE`, or null. */
    fun lock(
        organisationId: UUID,
        id: UUID,
    ): ShareReversal?

    /** Whether a request for the movement awaits a decision. */
    fun hasPending(
        organisationId: UUID,
        movementId: UUID,
    ): Boolean

    /** Moves a PENDING request to [to]; false when it is no longer pending. */
    fun decide(
        reversal: ShareReversal,
        to: ShareReversalStatus,
        actorId: UUID,
        reason: String?,
    ): Boolean
}
