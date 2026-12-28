package com.finaxis.platform.member.adapter.inbound.web.dto

import com.finaxis.platform.common.web.api.ActorRefResponse
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.MemberActCommand
import com.finaxis.platform.member.application.MemberReasonCommand
import com.finaxis.platform.member.application.MemberTransitionEntry
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.application.query.MemberCaptureOptions
import com.finaxis.platform.member.application.query.MemberReadiness
import com.finaxis.platform.member.application.query.ReadinessWarning
import com.finaxis.platform.member.application.query.UpkeepReadiness
import com.finaxis.platform.member.domain.ApplicationProblem
import com.finaxis.platform.member.domain.FreeText
import com.finaxis.platform.member.domain.RequirementSection
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

private const val REASON = 500

/** An act on an application, naming the version the caller read. */
data class MemberActRequest(
    @field:NotNull
    @field:Min(0)
    val rowVersion: Long?,
) {
    /** The command form; validation has run. */
    fun toCommand(
        actor: MemberActor,
        memberId: UUID,
    ) = MemberActCommand(actor, memberId, checkNotNull(rowVersion))
}

/** An act that needs a reason. Free text; the string form holds none of it. */
data class MemberReasonRequest(
    @field:NotNull
    @field:Min(0)
    val rowVersion: Long?,
    @field:NotBlank
    @field:Size(max = REASON)
    @field:Schema(description = "1-500 characters; kept on the member, never in a log.")
    val reason: String?,
) {
    /** The command form; validation has run. */
    fun toCommand(
        actor: MemberActor,
        memberId: UUID,
    ) = MemberReasonCommand(
        actor,
        memberId,
        checkNotNull(rowVersion),
        FreeText.trim(checkNotNull(reason)),
    )

    override fun toString(): String = "MemberReasonRequest([redacted])"
}

/** One unmet requirement: a code, where to put it right and the name of what is missing. */
data class MemberRequirementResponse(
    val code: String,
    val section: RequirementSection,
    @field:Schema(description = "A document or identifier type, never a value.")
    val item: String?,
)

/** What a draft still lacks. */
data class MemberReadinessResponse(
    val memberId: UUID,
    val rowVersion: Long,
    val requirements: List<MemberRequirementResponse>,
    val warnings: List<ReadinessWarning>,
    val blockedBy: List<String>,
)

/** What keeps a pending change or an open KYC review from being approved. */
data class UpkeepReadinessResponse(
    val requirements: List<MemberRequirementResponse>,
    @field:Schema(
        description =
            "The refusal codes of what else stops it, such as `member.change_pending` or a " +
                "value the regulatory pack lacks.",
    )
    val blockedBy: List<String>,
)

/** What an officer may capture now. */
data class MemberCaptureOptionsResponse(
    val memberTypes: List<MemberType>,
    val languages: List<String>,
    val defaultLanguage: String,
    val blockedBy: List<String>,
)

/** One transition of a member. */
data class MemberTransitionResponse(
    val id: UUID,
    val transition: String,
    val fromStatus: String,
    val toStatus: String,
    val occurredAt: OffsetDateTime,
    val actorId: UUID?,
    val reason: String?,
    @field:Schema(description = PEOPLE_NOTE)
    val people: List<ActorRefResponse>? = null,
) : NamesPeople<MemberTransitionResponse> {
    override fun personIds() = listOf(actorId)

    override fun withPeople(people: List<ActorRefResponse>) = copy(people = people)
}

/** The readiness answer. */
fun MemberReadiness.toResponse() =
    MemberReadinessResponse(
        memberId = memberId,
        rowVersion = rowVersion,
        requirements = requirements.map { it.toResponse() },
        warnings = warnings,
        blockedBy = blockedBy,
    )

/** What a change or a review still needs. */
fun UpkeepReadiness.toResponse() =
    UpkeepReadinessResponse(requirements.map { it.toResponse() }, blockedBy)

private fun ApplicationProblem.toResponse() =
    MemberRequirementResponse(requirement.code, requirement.section, item)

/** The capture-options answer. */
fun MemberCaptureOptions.toResponse() =
    MemberCaptureOptionsResponse(memberTypes, languages, defaultLanguage, blockedBy)

/** The history entry. */
fun MemberTransitionEntry.toResponse() =
    MemberTransitionResponse(
        id = id,
        transition = transition,
        fromStatus = fromStatus,
        toStatus = toStatus,
        occurredAt = OffsetDateTime.ofInstant(occurredAt, ZoneOffset.UTC),
        actorId = actorId,
        reason = reason,
    )
