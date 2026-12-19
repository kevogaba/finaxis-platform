package com.finaxis.platform.regulatory.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonInclude
import com.finaxis.platform.regulatory.application.catalog.CitationRule
import com.finaxis.platform.regulatory.application.catalog.ParameterChangeKind
import com.finaxis.platform.regulatory.application.packs.PackVersionLimits
import com.finaxis.platform.regulatory.domain.RegulatoryPackStatus
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * One cited parameter of a proposed or amended version (#513, ADR 0060 W2). The value is any JSON
 * value; the service checks it against the catalogue for the pack's licence class.
 *
 * `@Size` counts UTF-16 units, while the services count code points, so a supplementary-character
 * citation of exactly [CitationRule.MAXIMUM_LENGTH] code points is a 400 here (accepted).
 */
data class RegulatoryParameterRequest(
    @field:NotBlank
    @field:Size(max = 100)
    @field:Schema(
        description = "The catalogue key of the parameter.",
        example = "min_liquidity_ratio_pct",
    )
    val parameterKey: String?,
    @field:Schema(
        description = "The storage type; omitted to take the catalogue's type.",
        example = "PERCENT",
    )
    val valueType: RegulatoryParameterValueType? = null,
    @field:NotNull
    @field:Schema(
        implementation = Any::class,
        description = "The value as JSON: a number, a string, a boolean or an array.",
        example = "16.0000",
    )
    val value: JsonNode?,
    @field:NotBlank
    @field:Size(max = CitationRule.MAXIMUM_LENGTH)
    @field:Schema(
        description = "The source that sources the value.",
        example = "GN 675 of 2019, reg 46(1)",
    )
    val sourceCitation: String?,
)

/** The body that proposes a `DRAFT` version of a pack (#513, row 6). */
data class ProposePackVersionRequest(
    @field:NotNull
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(type = "string", example = "01-01-2027", description = "First day in force.")
    val effectiveFrom: LocalDate?,
    @field:NotBlank
    @field:Size(max = PackVersionLimits.MAX_SUMMARY)
    @field:Schema(description = "What this version changes.", example = "Liquidity ratio update")
    val changeSummary: String?,
    @field:NotNull
    @field:Size(min = 1, max = PackVersionLimits.MAX_PARAMETERS)
    @field:Schema(description = "The complete parameter set of the version (1 to 100).")
    val parameters: List<@Valid RegulatoryParameterRequest>?,
)

/** The body that amends a `DRAFT` version: the whole new parameter set (#513, row 7). */
data class AmendPackVersionRequest(
    @field:NotNull
    @field:Size(min = 1, max = PackVersionLimits.MAX_PARAMETERS)
    @field:Schema(description = "The complete new parameter set (1 to 100); one new revision.")
    val parameters: List<@Valid RegulatoryParameterRequest>?,
)

/**
 * A reason on a withdrawal, a return, or a rejection. It is optional on the wire because the
 * services own "required" and "at most 500 characters", and answer their own codes.
 */
data class RegulatoryReasonRequest(
    @field:Schema(description = "Why. Required by the service; at most 500 characters.")
    val reason: String? = null,
)

/** A cited parameter as stored on a version (#513, rows 4 and 5). */
data class RegulatoryParameterResponse(
    @field:Schema(description = "The catalogue key.", example = "min_liquidity_ratio_pct")
    val parameterKey: String,
    @field:Schema(description = "The storage type.", example = "PERCENT")
    val valueType: RegulatoryParameterValueType,
    @field:Schema(implementation = Any::class, description = "The value as JSON.")
    val value: JsonNode,
    @field:Schema(description = "The source that sources the value.")
    val sourceCitation: String,
)

/** A pack of the platform's regulatory reference data (#513, rows 1 and 2). */
data class RegulatoryPackResponse(
    @field:Schema(description = "The pack's id.")
    val id: UUID,
    @field:Schema(description = "The pack's code, `market-regulator-licence_class`.")
    val packCode: String,
    @field:Schema(description = "The ISO 3166-1 market code.", example = "KE")
    val marketCode: String,
    @field:Schema(description = "The regulator's short code.", example = "SASRA")
    val regulator: String,
    @field:Schema(description = "The licence class the catalogue checks parameters by.")
    val licenceClass: String,
    @field:Schema(description = "The pack's name.")
    val name: String,
    @field:Schema(description = "`ACTIVE` or `RETIRED`.")
    val status: RegulatoryPackStatus,
)

/** A version of a pack, without its parameters (#513, row 3). */
data class RegulatoryPackVersionResponse(
    @field:Schema(description = "The version's id.")
    val id: UUID,
    @field:Schema(description = "The pack the version belongs to.")
    val packId: UUID,
    @field:Schema(description = "The version number, from 1, per pack.")
    val versionNumber: Int,
    @field:Schema(description = "The version's status.")
    val status: RegulatoryPackVersionStatus,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(description = "The return, rejection or withdrawal reason, if any.")
    val statusReason: String?,
    @field:Schema(type = "string", example = "01-01-2027")
    val effectiveFrom: LocalDate,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(type = "string", description = "The last day in force, or null when open.")
    val effectiveTo: LocalDate?,
    @field:Schema(description = "What this version changes.")
    val changeSummary: String,
    @field:Schema(description = "The parameter revision the version's parameters are at.")
    val parameterRevision: Int,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(description = "The digest recorded at submission, or null before it.")
    val contentDigest: String?,
    @field:Schema(description = "The person who proposed the version.")
    val proposedBy: UUID,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(description = "The person who submitted the version, or null.")
    val submittedBy: UUID?,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(description = "When the version was submitted, or null.")
    val submittedAt: OffsetDateTime?,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(description = "The person who approved the version, or null.")
    val approvedBy: UUID?,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(description = "When the version was approved, or null.")
    val approvedAt: OffsetDateTime?,
)

/** A version with its parameters at its current revision (#513, row 4). */
data class RegulatoryPackVersionDetailResponse(
    @field:Schema(description = "The version's id.")
    val id: UUID,
    @field:Schema(description = "The pack the version belongs to.")
    val packId: UUID,
    @field:Schema(description = "The version number, from 1, per pack.")
    val versionNumber: Int,
    @field:Schema(description = "The version's status.")
    val status: RegulatoryPackVersionStatus,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(description = "The return, rejection or withdrawal reason, if any.")
    val statusReason: String?,
    @field:Schema(type = "string", example = "01-01-2027")
    val effectiveFrom: LocalDate,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(type = "string", description = "The last day in force, or null when open.")
    val effectiveTo: LocalDate?,
    @field:Schema(description = "What this version changes.")
    val changeSummary: String,
    @field:Schema(description = "The parameter revision the parameters are at.")
    val parameterRevision: Int,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(description = "The digest recorded at submission, or null before it.")
    val contentDigest: String?,
    @field:Schema(description = "The person who proposed the version.")
    val proposedBy: UUID,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(description = "The person who submitted the version, or null.")
    val submittedBy: UUID?,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(description = "When the version was submitted, or null.")
    val submittedAt: OffsetDateTime?,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(description = "The person who approved the version, or null.")
    val approvedBy: UUID?,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(description = "When the version was approved, or null.")
    val approvedAt: OffsetDateTime?,
    @field:Schema(description = "The parameters at the current revision, by key.")
    val parameters: List<RegulatoryParameterResponse>,
)

/** A value and its citation, one side of a difference (#513, row 5). */
data class CitedValueResponse(
    @field:Schema(description = "The storage type of the value.")
    val valueType: RegulatoryParameterValueType,
    @field:Schema(implementation = Any::class, description = "The value as JSON.")
    val value: JsonNode,
    @field:Schema(description = "The source that sources the value.")
    val sourceCitation: String,
)

/** One key that differs between two versions (#513, row 5, decision G). */
data class ParameterDifferenceResponse(
    @field:Schema(description = "The catalogue key.")
    val parameterKey: String,
    @field:Schema(description = "`ADDED`, `REMOVED` or `CHANGED`.")
    val kind: ParameterChangeKind,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(description = "The value in the baseline, or null when it was added.")
    val before: CitedValueResponse?,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(description = "The value in the diffed version, or null when it was removed.")
    val after: CitedValueResponse?,
)

/** The difference between a version and its baseline (#513, row 5). */
data class RegulatoryPackVersionDiffResponse(
    @field:Schema(description = "The version diffed (the 'after' side).")
    val versionId: UUID,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(description = "The baseline (the 'before' side), or null for a first version.")
    val againstVersionId: UUID?,
    @field:Schema(description = "The keys that differ, sorted by key; empty when none do.")
    val differences: List<ParameterDifferenceResponse>,
)
