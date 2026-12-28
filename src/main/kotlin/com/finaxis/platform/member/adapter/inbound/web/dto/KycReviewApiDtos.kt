package com.finaxis.platform.member.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.common.web.api.ActorRefResponse
import com.finaxis.platform.member.application.kyc.KycReview
import com.finaxis.platform.member.application.kyc.QueuedKycReview
import com.finaxis.platform.member.domain.KycReviewOutcome
import com.finaxis.platform.member.domain.KycReviewStatus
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

/** The version of the review an act was read at. */
data class KycReviewVersionRequest(
    @field:NotNull
    @field:Min(0)
    val rowVersion: Long?,
)

/** A return and why. The string form holds no reason. */
data class ReturnKycReviewRequest(
    @field:NotNull
    @field:Min(0)
    val rowVersion: Long?,
    @field:NotBlank
    @field:Size(max = REASON)
    val reason: String?,
) {
    override fun toString(): String = "ReturnKycReviewRequest([redacted])"
}

/** The answer of a review mutation: ids, status and version only (ADR 0062 P11). */
data class KycReviewMutationResponse(
    val id: UUID,
    val memberId: UUID,
    val status: KycReviewStatus,
    val rowVersion: Long,
)

/** One review of a member. The string form holds no reason. */
data class KycReviewResponse(
    val id: UUID,
    val memberId: UUID,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(type = "string", example = "31-01-2030")
    val dueOn: LocalDate,
    val status: KycReviewStatus,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(type = "string", description = "The business date of approval.")
    val completedOn: LocalDate?,
    @field:Schema(
        description = "UPDATED when a change to the member was approved since the last review.",
    )
    val outcome: KycReviewOutcome?,
    val submittedBy: UUID?,
    val submittedAt: OffsetDateTime?,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    @field:Schema(description = "Why the latest submission was returned.")
    val returnReason: String?,
    val rowVersion: Long,
    @field:Schema(description = PEOPLE_NOTE)
    val people: List<ActorRefResponse>? = null,
) : NamesPeople<KycReviewResponse> {
    override fun personIds() = listOf(submittedBy, decidedBy)

    override fun withPeople(people: List<ActorRefResponse>) = copy(people = people)

    override fun toString(): String = "KycReviewResponse(id=$id, status=$status)"
}

/** An open review in the work list, with what names its member. */
data class QueuedKycReviewResponse(
    val id: UUID,
    val memberId: UUID,
    val memberNumber: String?,
    val displayName: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(type = "string", example = "31-01-2030")
    val dueOn: LocalDate,
    @field:Schema(description = "Due before the current business date.")
    val overdue: Boolean,
    val status: KycReviewStatus,
    val submittedBy: UUID?,
    val submittedAt: OffsetDateTime?,
    val rowVersion: Long,
    @field:Schema(description = PEOPLE_NOTE)
    val people: List<ActorRefResponse>? = null,
) : NamesPeople<QueuedKycReviewResponse> {
    override fun personIds() = listOf(submittedBy)

    override fun withPeople(people: List<ActorRefResponse>) = copy(people = people)

    override fun toString(): String = "QueuedKycReviewResponse(id=$id, status=$status)"
}

/** The mutation answer of this review. */
fun KycReview.toMutationResponse() = KycReviewMutationResponse(id, memberId, status, rowVersion)

/** The list row of this review. */
fun KycReview.toResponse() =
    KycReviewResponse(
        id = id,
        memberId = memberId,
        dueOn = dueOn,
        status = status,
        completedOn = completedOn,
        outcome = outcome,
        submittedBy = submittedBy,
        submittedAt = submittedAt?.utc(),
        decidedBy = decidedBy,
        decidedAt = decidedAt?.utc(),
        returnReason = returnReason,
        rowVersion = rowVersion,
    )

/** The work list row of this review, late or not on [businessDate]. */
fun QueuedKycReview.toResponse(businessDate: LocalDate?) =
    QueuedKycReviewResponse(
        id = review.id,
        memberId = review.memberId,
        memberNumber = memberNumber,
        displayName = displayName,
        dueOn = review.dueOn,
        overdue = businessDate != null && review.dueOn.isBefore(businessDate),
        status = review.status,
        submittedBy = review.submittedBy,
        submittedAt = review.submittedAt?.utc(),
        rowVersion = review.rowVersion,
    )

private fun Instant.utc(): OffsetDateTime = OffsetDateTime.ofInstant(this, ZoneOffset.UTC)
