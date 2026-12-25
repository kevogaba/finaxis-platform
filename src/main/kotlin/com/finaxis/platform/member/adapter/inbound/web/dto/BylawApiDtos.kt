package com.finaxis.platform.member.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.member.application.bylaw.BylawPolicyVersion
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

private const val DATE_EXAMPLE = "01-01-2027"

/** One by-law value; its type follows the key (see the by-law catalogue). */
data class BylawParameterRequest(
    @field:NotBlank
    @field:Schema(example = "exit_notice_days")
    val parameterKey: String?,
    @field:NotNull
    @field:Schema(
        description =
            "entrance_fee and minimum_share_capital: {\"amount\": \"500\", \"currency\": " +
                "\"KES\"}; exit_notice_days and " +
                "dormancy_months: a whole number; allowed_member_types: a list of member types. " +
                "minimum_share_capital may be left out until the society has compulsory shares.",
    )
    val value: Any?,
)

/** A whole by-law version to propose; every key but `minimum_share_capital` is required. */
data class ProposeBylawRequest(
    @field:NotNull
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val effectiveFrom: LocalDate?,
    @field:NotNull
    @field:Size(max = 20)
    val parameters: List<@Valid BylawParameterRequest>?,
)

/** The reason of a rejection; the service requires and bounds it. */
data class BylawReasonRequest(
    @field:Schema(description = "Why the proposal is rejected: 1 to 500 characters.")
    val reason: String?,
)

/**
 * A by-law version as the API shows it; the tenant is the caller's own and is left out. The values
 * are an object by parameter name, not a list of `parameter_key` pairs, since a replayed
 * idempotent response refuses any field whose name holds the word `key`.
 */
data class BylawPolicyResponse(
    val id: UUID,
    val versionNumber: Int,
    val status: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val effectiveFrom: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val effectiveTo: LocalDate?,
    @field:Schema(
        description = "The values by parameter name, for example {\"exit_notice_days\": 60}.",
    )
    val parameters: Map<String, Any>,
    val proposedBy: UUID,
    val proposedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
    val rowVersion: Long,
)

/** The response of one by-law version. */
internal fun BylawPolicyVersion.toResponse() =
    BylawPolicyResponse(
        id = id,
        versionNumber = versionNumber,
        status = status.name,
        effectiveFrom = effectiveFrom,
        effectiveTo = effectiveTo,
        parameters = parameters.entries.associate { (key, value) -> key.key to value },
        proposedBy = proposedBy,
        proposedAt = OffsetDateTime.ofInstant(proposedAt, ZoneOffset.UTC),
        decidedBy = decidedBy,
        decidedAt = decidedAt?.let { OffsetDateTime.ofInstant(it, ZoneOffset.UTC) },
        decisionReason = decisionReason,
        rowVersion = rowVersion,
    )
