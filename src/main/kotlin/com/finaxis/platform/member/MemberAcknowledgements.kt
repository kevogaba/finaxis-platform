package com.finaxis.platform.member

import java.time.Instant
import java.util.UUID

/** What a member is asked to agree to (`chk_member_acknowledgement_purpose`). */
enum class AcknowledgementPurpose {
    /** To guarantee a loan. */
    GUARANTEE,
}

/** Where a request is. Only a pending one moves; it is expired from its expiry instant on. */
enum class AcknowledgementStatus {
    PENDING,
    CONFIRMED,
    DECLINED,
    EXPIRED,
    CANCELLED,
}

/** How a member agreed. An agreement is never inferred. */
enum class AcknowledgementMethod {
    /** The code sent to the member's phone (#548b). */
    SMS_CODE,

    /** A form the member signed, its scan held by staff. */
    SIGNED_FORM,
}

/**
 * One request that a member agree to something a product holds, named by [subjectRef]. It states
 * no amount. [status] is as it stands now: a pending request past [expiresAt] reads `EXPIRED`.
 * [awaitingConfirmation] is true while a signed form waits for a second person.
 */
data class MemberAcknowledgement(
    val id: UUID,
    val memberId: UUID,
    val purpose: AcknowledgementPurpose,
    val subjectRef: UUID,
    val status: AcknowledgementStatus,
    val expiresAt: Instant,
    val method: AcknowledgementMethod?,
    val signedFormDocumentId: UUID?,
    val awaitingConfirmation: Boolean,
    val requestedBy: UUID?,
    val requestedAt: Instant,
    val recordedBy: UUID?,
    val recordedAt: Instant?,
    val confirmedBy: UUID?,
    val confirmedAt: Instant?,
    val decidedAt: Instant?,
    val rowVersion: Long,
)

/** A product's request; [subjectRef] is its own id for what is agreed to. */
data class RequestAcknowledgement(
    val organisationId: UUID,
    val memberId: UUID,
    val purpose: AcknowledgementPurpose,
    val subjectRef: UUID,
    val expiresAt: Instant,
    val actorId: UUID,
)

/**
 * A product's own reasons against the answer to one of its requests, asked while the answer is
 * recorded, with the member held. Each is a stable code, never text or an amount. A product answers
 * for its own subjects only, and says nothing of any other.
 */
fun interface AcknowledgementCheck {
    /** Why [memberId] cannot agree to [subjectRef] now; empty when they can. */
    fun reasons(
        organisationId: UUID,
        memberId: UUID,
        subjectRef: UUID,
    ): Set<String>
}

/**
 * The way a product asks a member to agree (ADR 0062 D12) and learns whether they did. It asks no
 * permission: the product authorises its own act. Staff record the answer through the member
 * module's routes.
 */
interface MemberAcknowledgements {
    /**
     * Opens a request in the caller's transaction. Refused while the member is not eligible to
     * guarantee, and while one is pending for the same purpose and subject. Call it before any
     * lock of the product's own ([MemberStandings.lockForAct]).
     */
    fun request(command: RequestAcknowledgement): MemberAcknowledgement

    /** The request [acknowledgementId], or null, including another tenant's. */
    fun find(
        organisationId: UUID,
        acknowledgementId: UUID,
    ): MemberAcknowledgement?

    /** Withdraws a pending request, in the caller's transaction. */
    fun cancel(
        organisationId: UUID,
        acknowledgementId: UUID,
        actorId: UUID,
    ): MemberAcknowledgement
}
