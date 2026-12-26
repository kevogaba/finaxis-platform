package com.finaxis.platform.member.adapter.inbound.web.dto

import com.finaxis.platform.common.web.api.ActorRefResponse
import com.finaxis.platform.member.application.status.MemberStatusRequest
import com.finaxis.platform.member.application.status.QueuedMemberStatusRequest
import com.finaxis.platform.member.domain.MemberStatus
import com.finaxis.platform.member.domain.MemberStatusChangeKind
import com.finaxis.platform.member.domain.MemberStatusRequestStatus
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

private const val REASON = 500

/** A status change to propose. The string form holds no reason. */
data class MemberStatusChangeRequest(
    @field:NotNull
    val kind: MemberStatusChangeKind?,
    @field:NotBlank
    @field:Size(max = REASON)
    val reason: String?,
    @field:NotNull
    @field:Min(0)
    @field:Schema(description = "The member's version the caller read.")
    val rowVersion: Long?,
) {
    override fun toString(): String = "MemberStatusChangeRequest(kind=$kind, [redacted])"
}

/** The version of the status change an act was read at. */
data class MemberStatusVersionRequest(
    @field:NotNull
    @field:Min(0)
    val rowVersion: Long?,
)

/** A rejection and why. The string form holds no reason. */
data class RejectMemberStatusRequest(
    @field:NotNull
    @field:Min(0)
    val rowVersion: Long?,
    @field:NotBlank
    @field:Size(max = REASON)
    val reason: String?,
) {
    override fun toString(): String = "RejectMemberStatusRequest([redacted])"
}

/** The answer of a mutation: ids, status and version only (ADR 0062 P11). */
data class MemberStatusMutationResponse(
    val id: UUID,
    val memberId: UUID,
    val status: MemberStatusRequestStatus,
    val rowVersion: Long,
)

/** One status change of a member. The string form holds no reason. */
data class MemberStatusRequestResponse(
    val id: UUID,
    val memberId: UUID,
    val kind: MemberStatusChangeKind,
    val status: MemberStatusRequestStatus,
    val reason: String,
    val requestedBy: UUID,
    val requestedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    @field:Schema(description = "Why it was rejected.")
    val decisionReason: String?,
    val rowVersion: Long,
    @field:Schema(description = PEOPLE_NOTE)
    val people: List<ActorRefResponse>? = null,
) : NamesPeople<MemberStatusRequestResponse> {
    override fun personIds() = listOf(requestedBy, decidedBy)

    override fun withPeople(people: List<ActorRefResponse>) = copy(people = people)

    override fun toString(): String = "MemberStatusRequestResponse(id=$id, status=$status)"
}

/** A status change in the queue, with what names its member. */
data class QueuedMemberStatusRequestResponse(
    val id: UUID,
    val memberId: UUID,
    val memberNumber: String?,
    val displayName: String,
    @field:Schema(description = "The member's state now.")
    val memberStatus: MemberStatus,
    val kind: MemberStatusChangeKind,
    val status: MemberStatusRequestStatus,
    val requestedBy: UUID,
    val requestedAt: OffsetDateTime,
    val rowVersion: Long,
    @field:Schema(description = PEOPLE_NOTE)
    val people: List<ActorRefResponse>? = null,
) : NamesPeople<QueuedMemberStatusRequestResponse> {
    override fun personIds() = listOf(requestedBy)

    override fun withPeople(people: List<ActorRefResponse>) = copy(people = people)

    override fun toString(): String = "QueuedMemberStatusRequestResponse(id=$id, status=$status)"
}

/** The mutation answer of this request. */
fun MemberStatusRequest.toMutationResponse() =
    MemberStatusMutationResponse(id, memberId, status, rowVersion)

/** The list row of this request. */
fun MemberStatusRequest.toResponse() =
    MemberStatusRequestResponse(
        id = id,
        memberId = memberId,
        kind = kind,
        status = status,
        reason = reason,
        requestedBy = requestedBy,
        requestedAt = requestedAt.utc(),
        decidedBy = decidedBy,
        decidedAt = decidedAt?.utc(),
        decisionReason = decisionReason,
        rowVersion = rowVersion,
    )

/** The queue row of this request. */
fun QueuedMemberStatusRequest.toResponse() =
    QueuedMemberStatusRequestResponse(
        id = request.id,
        memberId = request.memberId,
        memberNumber = memberNumber,
        displayName = displayName,
        memberStatus = memberStatus,
        kind = request.kind,
        status = request.status,
        requestedBy = request.requestedBy,
        requestedAt = request.requestedAt.utc(),
        rowVersion = request.rowVersion,
    )

private fun Instant.utc(): OffsetDateTime = OffsetDateTime.ofInstant(this, ZoneOffset.UTC)
