package com.finaxis.platform.member.application.acknowledgement

import com.finaxis.platform.member.AcknowledgementMethod
import com.finaxis.platform.member.AcknowledgementPurpose
import com.finaxis.platform.member.AcknowledgementStatus
import com.finaxis.platform.member.MemberAcknowledgement
import com.finaxis.platform.member.RequestAcknowledgement
import java.time.Instant
import java.util.UUID

/** A request as its row holds it: a pending one past its expiry is still `PENDING` here. */
data class AcknowledgementRecord(
    val id: UUID,
    val organisationId: UUID,
    val memberId: UUID,
    val purpose: AcknowledgementPurpose,
    val subjectRef: UUID,
    val status: AcknowledgementStatus,
    val expiresAt: Instant,
    val method: AcknowledgementMethod?,
    val signedFormDocumentId: UUID?,
    val requestedBy: UUID?,
    val requestedAt: Instant,
    val recordedBy: UUID?,
    val recordedAt: Instant?,
    val confirmedBy: UUID?,
    val confirmedAt: Instant?,
    val decidedAt: Instant?,
    val rowVersion: Long,
) {
    /** True while a signed form waits for a second person. */
    val formWaiting: Boolean
        get() = status == AcknowledgementStatus.PENDING && signedFormDocumentId != null

    /** A request is expired from its expiry instant on. */
    fun expiredAt(now: Instant): Boolean = !now.isBefore(expiresAt)

    /** The request as it stands at [now]. */
    fun viewAt(now: Instant): MemberAcknowledgement {
        val pending = status == AcknowledgementStatus.PENDING
        val effective =
            if (pending && expiredAt(now)) AcknowledgementStatus.EXPIRED else status
        return MemberAcknowledgement(
            id = id,
            memberId = memberId,
            purpose = purpose,
            subjectRef = subjectRef,
            status = effective,
            expiresAt = expiresAt,
            method = method,
            signedFormDocumentId = signedFormDocumentId,
            awaitingConfirmation = formWaiting && !expiredAt(now),
            requestedBy = requestedBy,
            requestedAt = requestedAt,
            recordedBy = recordedBy,
            recordedAt = recordedAt,
            confirmedBy = confirmedBy,
            confirmedAt = confirmedAt,
            decidedAt = decidedAt,
            rowVersion = rowVersion,
        )
    }
}

/** A page of requests. */
data class AcknowledgementPage(
    val items: List<AcknowledgementRecord>,
    val totalItems: Long,
)

/** A form waiting for a second person, with what names its member. */
data class WaitingAcknowledgement(
    val acknowledgement: AcknowledgementRecord,
    val memberNumber: String?,
    val displayName: String,
) {
    override fun toString(): String = "WaitingAcknowledgement(id=${acknowledgement.id})"
}

/** A page of the forms waiting. */
data class WaitingAcknowledgementPage(
    val items: List<WaitingAcknowledgement>,
    val totalItems: Long,
)

/** The persistence port of `member_acknowledgement`, restricted to one tenant throughout. */
@Suppress("TooManyFunctions") // One method per query of the port.
interface MemberAcknowledgementStore {
    /** Inserts a `PENDING` request. */
    fun insert(request: RequestAcknowledgement): AcknowledgementRecord

    /** The request, unlocked. */
    fun find(
        organisationId: UUID,
        id: UUID,
    ): AcknowledgementRecord?

    /** The request, locked `FOR UPDATE`. */
    fun lock(
        organisationId: UUID,
        id: UUID,
    ): AcknowledgementRecord?

    /** The pending row of this member, purpose and subject, expired or not, locked. */
    fun lockPending(
        organisationId: UUID,
        memberId: UUID,
        purpose: AcknowledgementPurpose,
        subjectRef: UUID,
    ): AcknowledgementRecord?

    /** Writes the progress columns of [after] over the locked [before] and bumps its version. */
    fun update(
        before: AcknowledgementRecord,
        after: AcknowledgementRecord,
        actorId: UUID,
    ): AcknowledgementRecord

    /** A page of the member's requests, newest first. */
    fun ofMember(
        organisationId: UUID,
        memberId: UUID,
        page: Int,
        size: Int,
    ): AcknowledgementPage

    /**
     * A page of the pending, unexpired requests at [now] whose form waits, oldest first;
     * [visibleBranchIds] null means every home branch.
     */
    fun waiting(
        organisationId: UUID,
        visibleBranchIds: Set<UUID>?,
        now: Instant,
        page: Int,
        size: Int,
    ): WaitingAcknowledgementPage

    /** Every request of the member, oldest first. */
    fun allOfMember(
        organisationId: UUID,
        memberId: UUID,
    ): List<AcknowledgementRecord>

    /** Cancels every pending request of the member. */
    fun cancelPending(
        organisationId: UUID,
        memberId: UUID,
        at: Instant,
        actorId: UUID,
    )
}
