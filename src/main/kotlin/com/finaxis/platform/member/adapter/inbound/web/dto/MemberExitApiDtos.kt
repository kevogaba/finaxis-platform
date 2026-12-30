package com.finaxis.platform.member.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.common.web.api.ActorRefResponse
import com.finaxis.platform.member.MemberExitKind
import com.finaxis.platform.member.application.exit.DroppedCancellationOutcome
import com.finaxis.platform.member.application.exit.MemberExit
import com.finaxis.platform.member.application.query.MemberExitView
import com.finaxis.platform.member.application.query.QueuedMemberExitView
import com.finaxis.platform.member.domain.MemberExitEvidence
import com.finaxis.platform.member.domain.MemberExitStatus
import com.finaxis.platform.member.domain.MemberStatus
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

private const val REASON = 500

private const val REFERENCE = 100

/** An exit to request. The string form holds no free text. */
data class RequestMemberExitRequest(
    @field:NotNull
    val kind: MemberExitKind?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(
        type = "string",
        example = "31-12-2026",
        description =
            "When a voluntary leaver gave notice, from admission to today; today when omitted.",
    )
    val noticeGivenOn: LocalDate?,
    @field:Size(max = REFERENCE)
    @field:Schema(description = "The resolution that expelled the member; expulsion only.")
    val resolutionReference: String?,
    @field:NotNull
    @field:Min(0)
    @field:Schema(description = "The member's version the caller read.")
    val rowVersion: Long?,
) {
    override fun toString(): String = "RequestMemberExitRequest(kind=$kind, [redacted])"
}

/** The resolution reference of an expulsion. */
data class MemberExitResolutionRequest(
    @field:NotBlank
    @field:Size(max = REFERENCE)
    val resolutionReference: String?,
    @field:NotNull
    @field:Min(0)
    @field:Schema(description = "The exit's version the caller read.")
    val rowVersion: Long?,
) {
    override fun toString(): String = "MemberExitResolutionRequest([redacted])"
}

/** A cancellation of an exit and why. The string form holds no reason. */
data class WithdrawMemberExitRequest(
    @field:NotBlank
    @field:Size(max = REASON)
    val reason: String?,
    @field:NotNull
    @field:Min(0)
    @field:Schema(description = "The exit's version the caller read.")
    val rowVersion: Long?,
) {
    override fun toString(): String = "WithdrawMemberExitRequest([redacted])"
}

/** Why a waiting cancellation is rejected. The string form holds no reason. */
data class RejectMemberExitCancellationRequest(
    @field:NotBlank
    @field:Size(max = REASON)
    val reason: String?,
    @field:NotNull
    @field:Min(0)
    @field:Schema(description = "The exit's version the caller read.")
    val rowVersion: Long?,
) {
    override fun toString(): String = "RejectMemberExitCancellationRequest([redacted])"
}

/** A cancellation that did not go ahead. */
data class DroppedExitCancellationResponse(
    val outcome: DroppedCancellationOutcome,
    val requestedBy: UUID,
    val requestedAt: OffsetDateTime,
    val reason: String?,
    val decidedBy: UUID,
    val decidedAt: OffsetDateTime,
    @field:Schema(description = "Set for a rejection.")
    val rejectionReason: String?,
) {
    override fun toString(): String = "DroppedExitCancellationResponse(outcome=$outcome)"
}

/** The version of the exit an act was read at. */
data class MemberExitVersionRequest(
    @field:NotNull
    @field:Min(0)
    val rowVersion: Long?,
)

/**
 * The answer of a mutation (ADR 0062 P11). An exit still `REQUESTED` after a withdraw waits for a
 * second person.
 */
data class MemberExitMutationResponse(
    val id: UUID,
    val memberId: UUID,
    val status: MemberExitStatus,
    val rowVersion: Long,
)

/** The answer of an evidence upload. */
data class MemberExitDocumentResponse(
    val id: UUID,
    val memberId: UUID,
    val documentId: UUID,
    val status: MemberExitStatus,
    val rowVersion: Long,
)

/** A cancellation that waits, or the one that withdrew the exit. */
data class MemberExitWithdrawalResponse(
    val requestedBy: UUID,
    val requestedAt: OffsetDateTime,
    val reason: String?,
) {
    override fun toString(): String = "MemberExitWithdrawalResponse(requestedBy=$requestedBy)"
}

/** What one product says of an exit. */
data class MemberExitClearanceResponse(
    val product: String,
    val reasons: List<String>,
)

/** A nominee to call; `contact` only for a holder of `member_exit.approve`. */
data class NomineeToCallResponse(
    val relatedPartyId: UUID,
    val fullName: String,
    val contact: String?,
) {
    override fun toString(): String = "NomineeToCallResponse(relatedPartyId=$relatedPartyId)"
}

/** One exit of a member. The string form holds no free text. */
data class MemberExitResponse(
    val id: UUID,
    val memberId: UUID,
    val kind: MemberExitKind,
    val status: MemberExitStatus,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val noticeGivenOn: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(description = "When the notice ends.")
    val effectiveOn: LocalDate,
    val daysRemaining: Long?,
    val previousStatus: MemberStatus,
    val deathRecordDocumentId: UUID?,
    val signedFormDocumentId: UUID?,
    val resolutionReference: String?,
    @field:Schema(description = "What the exit still needs before it can complete.")
    val missingEvidence: List<MemberExitEvidence>,
    @field:Schema(
        description = "Each product's reason codes, now or when the exit completed.",
    )
    val clearance: List<MemberExitClearanceResponse>,
    @field:Schema(description = "Nothing stops a second person completing the exit today.")
    val readyToComplete: Boolean,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(
        description =
            "The day by which the regulatory pack wants the member's deposits refunded. Null " +
                "when it states none, there are none or the exit is over. A late one completes.",
    )
    val refundDueOn: LocalDate?,
    @field:Schema(
        description =
            "Nominees of a completed death exit whom no SMS or email can reach, for staff to call.",
    )
    val nomineesToCall: List<NomineeToCallResponse>,
    @field:Schema(
        description =
            "Who recorded an open exit, stated its resolution or added its evidence. While " +
                "`require_maker_checker_for_member_exit_completion` is on, none of them may " +
                "complete it. Empty once the exit is over.",
    )
    val makerIds: List<UUID>,
    val withdrawal: MemberExitWithdrawalResponse?,
    @field:Schema(description = "The newest cancellations rejected or taken back, at most 10.")
    val droppedCancellations: List<DroppedExitCancellationResponse>,
    val requestedBy: UUID,
    val requestedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val rowVersion: Long,
    @field:Schema(description = PEOPLE_NOTE)
    val people: List<ActorRefResponse>? = null,
) : NamesPeople<MemberExitResponse> {
    override fun personIds() =
        listOf(requestedBy, withdrawal?.requestedBy, decidedBy) + makerIds +
            droppedCancellations.flatMap { listOf(it.requestedBy, it.decidedBy) }

    override fun withPeople(people: List<ActorRefResponse>) = copy(people = people)

    override fun toString(): String = "MemberExitResponse(id=$id, status=$status)"
}

/** An exit in the queue, with what names its member. */
data class QueuedMemberExitResponse(
    val id: UUID,
    val memberId: UUID,
    val memberNumber: String?,
    val displayName: String,
    @field:Schema(description = "The member's state now.")
    val memberStatus: MemberStatus,
    val kind: MemberExitKind,
    val status: MemberExitStatus,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val effectiveOn: LocalDate,
    val daysRemaining: Long?,
    @field:Schema(description = "A cancellation waits for a second person.")
    val withdrawalPending: Boolean,
    val requestedBy: UUID,
    val requestedAt: OffsetDateTime,
    val rowVersion: Long,
    @field:Schema(description = PEOPLE_NOTE)
    val people: List<ActorRefResponse>? = null,
) : NamesPeople<QueuedMemberExitResponse> {
    override fun personIds() = listOf(requestedBy)

    override fun withPeople(people: List<ActorRefResponse>) = copy(people = people)

    override fun toString(): String = "QueuedMemberExitResponse(id=$id, status=$status)"
}

/** The mutation answer of this exit. */
fun MemberExit.toMutationResponse() = MemberExitMutationResponse(id, memberId, status, rowVersion)

/** The list row of this exit. */
fun MemberExitView.toResponse() =
    MemberExitResponse(
        id = exit.id,
        memberId = exit.memberId,
        kind = exit.kind,
        status = exit.status,
        noticeGivenOn = exit.noticeGivenOn,
        effectiveOn = exit.effectiveOn,
        daysRemaining = daysRemaining,
        previousStatus = exit.previousStatus,
        deathRecordDocumentId = exit.deathRecordDocumentId,
        signedFormDocumentId = exit.signedFormDocumentId,
        resolutionReference = exit.resolutionReference,
        missingEvidence = missingEvidence,
        clearance = clearance.map { MemberExitClearanceResponse(it.product, it.reasons) },
        readyToComplete = readyToComplete,
        refundDueOn = refundDueOn,
        nomineesToCall =
            nomineesToCall.map {
                NomineeToCallResponse(it.relatedPartyId, it.fullName, it.contact)
            },
        makerIds = makers,
        withdrawal =
            exit.withdrawal?.let {
                MemberExitWithdrawalResponse(it.requestedBy, it.requestedAt.utc(), it.reason)
            },
        droppedCancellations =
            droppedCancellations.map {
                DroppedExitCancellationResponse(
                    it.outcome,
                    it.asked.requestedBy,
                    it.asked.requestedAt.utc(),
                    it.asked.reason,
                    it.decidedBy,
                    it.decidedAt.utc(),
                    it.rejectionReason,
                )
            },
        requestedBy = exit.requestedBy,
        requestedAt = exit.requestedAt.utc(),
        decidedBy = exit.decidedBy,
        decidedAt = exit.decidedAt?.utc(),
        rowVersion = exit.rowVersion,
    )

/** The queue row of this exit. */
fun QueuedMemberExitView.toResponse() =
    QueuedMemberExitResponse(
        id = entry.exit.id,
        memberId = entry.exit.memberId,
        memberNumber = entry.memberNumber,
        displayName = entry.displayName,
        memberStatus = entry.memberStatus,
        kind = entry.exit.kind,
        status = entry.exit.status,
        effectiveOn = entry.exit.effectiveOn,
        daysRemaining = daysRemaining,
        withdrawalPending = entry.exit.withdrawalPending,
        requestedBy = entry.exit.requestedBy,
        requestedAt = entry.exit.requestedAt.utc(),
        rowVersion = entry.exit.rowVersion,
    )

private fun Instant.utc(): OffsetDateTime = OffsetDateTime.ofInstant(this, ZoneOffset.UTC)
