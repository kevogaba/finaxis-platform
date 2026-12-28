package com.finaxis.platform.member.adapter.inbound.web.dto

import com.finaxis.platform.common.web.api.ActorRefResponse
import com.finaxis.platform.member.application.employer.Employer
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

private const val MAX_CODE = 40
private const val MAX_NAME = 200

/** An employer to register. */
data class RegisterEmployerRequest(
    @field:NotBlank
    @field:Size(max = MAX_CODE)
    val code: String?,
    @field:NotBlank
    @field:Size(max = MAX_NAME)
    val name: String?,
    @field:Size(max = MAX_CODE)
    @field:Schema(description = "Optional; several employers may share one.")
    val checkOffCode: String?,
)

/** The new name and check-off code of an employer; a blank code removes it. */
data class ChangeEmployerRequest(
    @field:NotNull
    @field:Min(0)
    val rowVersion: Long?,
    @field:NotBlank
    @field:Size(max = MAX_NAME)
    val name: String?,
    @field:Size(max = MAX_CODE)
    val checkOffCode: String?,
)

/** The version of the employer a proposal or approval acts on. */
data class EmployerVersionRequest(
    @field:NotNull
    @field:Min(0)
    val rowVersion: Long?,
)

/** A rejection and its reason; the service requires and bounds the reason. */
data class RejectEmployerRequest(
    @field:NotNull
    @field:Min(0)
    val rowVersion: Long?,
    @field:Schema(description = "Why the proposal is rejected: 1 to 500 characters.")
    val reason: String?,
)

/** An employer as the API shows it, with what waits for a second person. */
data class EmployerResponse(
    val id: UUID,
    val code: String,
    val name: String,
    val checkOffCode: String?,
    val status: String,
    val proposedName: String?,
    val proposedCheckOffCode: String?,
    val proposedStatus: String?,
    val proposedBy: UUID,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
    @field:Schema(description = "True when the proposer withdrew the last proposal.")
    val proposalWithdrawn: Boolean,
    val rowVersion: Long,
    @field:Schema(description = PEOPLE_NOTE)
    val people: List<ActorRefResponse>? = null,
) : NamesPeople<EmployerResponse> {
    override fun personIds() = listOf(proposedBy, decidedBy)

    override fun withPeople(people: List<ActorRefResponse>) = copy(people = people)
}

/** The response of one employer. */
internal fun Employer.toResponse() =
    EmployerResponse(
        id = id,
        code = code,
        name = name,
        checkOffCode = checkOffCode,
        status = status.name,
        proposedName = proposedName,
        proposedCheckOffCode = proposedCheckOffCode,
        proposedStatus = proposedStatus?.name,
        proposedBy = proposedBy,
        decidedBy = decidedBy,
        decidedAt = decidedAt?.let { OffsetDateTime.ofInstant(it, ZoneOffset.UTC) },
        decisionReason = decisionReason,
        proposalWithdrawn = proposalWithdrawn,
        rowVersion = rowVersion,
    )

/** An active employer as an officer picks it for an application. */
data class EmployerOptionResponse(
    val id: UUID,
    val code: String,
    val name: String,
)

/** This employer as a choice. */
internal fun Employer.toOptionResponse() = EmployerOptionResponse(id, code, name)
