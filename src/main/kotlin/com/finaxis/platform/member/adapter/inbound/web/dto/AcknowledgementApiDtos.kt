package com.finaxis.platform.member.adapter.inbound.web.dto

import com.finaxis.platform.common.web.api.ActorRefResponse
import com.finaxis.platform.member.AcknowledgementMethod
import com.finaxis.platform.member.AcknowledgementPurpose
import com.finaxis.platform.member.AcknowledgementStatus
import com.finaxis.platform.member.GuarantorEligibilityResult
import com.finaxis.platform.member.MemberAcknowledgement
import com.finaxis.platform.member.application.acknowledgement.AcknowledgementRecord
import com.finaxis.platform.member.application.query.QueuedAcknowledgement
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** The version of the request an act was read at. */
data class AcknowledgementVersionRequest(
    @field:NotNull
    @field:Min(0)
    val rowVersion: Long?,
)

/** The code a member received, typed in by staff. */
data class ConfirmAcknowledgementRequest(
    @field:NotNull
    @field:Min(0)
    val rowVersion: Long?,
    @field:NotNull
    @field:Pattern(regexp = "[0-9]{6}")
    val code: String?,
) {
    /** The code is never printed. */
    override fun toString(): String = "ConfirmAcknowledgementRequest(rowVersion=$rowVersion)"
}

/** The answer of a request mutation: ids, states and version only (ADR 0062 P11). */
data class AcknowledgementMutationResponse(
    val id: UUID,
    val memberId: UUID,
    val status: AcknowledgementStatus,
    val awaitingConfirmation: Boolean,
    val rowVersion: Long,
)

/** One request that a member agree. It holds no amount. */
data class AcknowledgementResponse(
    val id: UUID,
    val memberId: UUID,
    val purpose: AcknowledgementPurpose,
    @field:Schema(description = "The product's own id of what is agreed to.")
    val subjectRef: UUID,
    val status: AcknowledgementStatus,
    val expiresAt: OffsetDateTime,
    val method: AcknowledgementMethod?,
    @field:Schema(description = "True while a signed form waits for a second person.")
    val awaitingConfirmation: Boolean,
    @field:Schema(description = "The scan, read as a member document.")
    val signedFormDocumentId: UUID?,
    val requestedBy: UUID?,
    val requestedAt: OffsetDateTime,
    val recordedBy: UUID?,
    val recordedAt: OffsetDateTime?,
    val confirmedBy: UUID?,
    val confirmedAt: OffsetDateTime?,
    val decidedAt: OffsetDateTime?,
    val rowVersion: Long,
    @field:Schema(
        description =
            "Whether a code can be texted to the member. False with no SMS provider or no " +
                "phone number: record a signed form.",
    )
    val smsAvailable: Boolean,
    @field:Schema(description = PEOPLE_NOTE)
    val people: List<ActorRefResponse>? = null,
) : NamesPeople<AcknowledgementResponse> {
    override fun personIds() = listOf(requestedBy, recordedBy, confirmedBy)

    override fun withPeople(people: List<ActorRefResponse>) = copy(people = people)
}

/** A form waiting for a second person, with what names its member. */
data class QueuedAcknowledgementResponse(
    val memberNumber: String?,
    val displayName: String,
    val acknowledgement: AcknowledgementResponse,
) : NamesPeople<QueuedAcknowledgementResponse> {
    override fun personIds() = acknowledgement.personIds()

    override fun withPeople(people: List<ActorRefResponse>) =
        copy(acknowledgement = acknowledgement.withPeople(people))

    override fun toString(): String = "QueuedAcknowledgementResponse(id=${acknowledgement.id})"
}

/** Whether a member may guarantee. */
data class GuarantorEligibilityResponse(
    val memberId: UUID,
    val eligible: Boolean,
    @field:Schema(
        description =
            "Why not: standing reasons, NOT_INDIVIDUAL, or a product's own code. Empty when " +
                "eligible.",
    )
    val reasons: List<String>,
)

internal fun AcknowledgementRecord.toMutationResponse() =
    AcknowledgementMutationResponse(id, memberId, status, formWaiting, rowVersion)

internal fun MemberAcknowledgement.toResponse(smsAvailable: Boolean) =
    AcknowledgementResponse(
        id = id,
        memberId = memberId,
        purpose = purpose,
        subjectRef = subjectRef,
        status = status,
        expiresAt = expiresAt.utc(),
        method = method,
        awaitingConfirmation = awaitingConfirmation,
        signedFormDocumentId = signedFormDocumentId,
        requestedBy = requestedBy,
        requestedAt = requestedAt.utc(),
        recordedBy = recordedBy,
        recordedAt = recordedAt?.utc(),
        confirmedBy = confirmedBy,
        confirmedAt = confirmedAt?.utc(),
        decidedAt = decidedAt?.utc(),
        rowVersion = rowVersion,
        smsAvailable = smsAvailable,
    )

internal fun QueuedAcknowledgement.toResponse() =
    QueuedAcknowledgementResponse(
        memberNumber,
        displayName,
        acknowledgement.toResponse(smsAvailable),
    )

internal fun GuarantorEligibilityResult.toResponse() =
    GuarantorEligibilityResponse(memberId, eligible, reasons.sorted())

private fun Instant.utc(): OffsetDateTime = atOffset(ZoneOffset.UTC)
