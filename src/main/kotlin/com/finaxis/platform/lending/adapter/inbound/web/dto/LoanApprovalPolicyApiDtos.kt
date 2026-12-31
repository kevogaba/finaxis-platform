package com.finaxis.platform.lending.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.lending.application.policy.LoanApprovalPolicy
import com.finaxis.platform.lending.application.policy.LoanPolicyTerms
import com.finaxis.platform.lending.application.policy.LoanRoute
import com.finaxis.platform.lending.domain.AmountBand
import com.finaxis.platform.lending.domain.LoanFlag
import com.finaxis.platform.lending.domain.LoanStageType
import com.finaxis.platform.lending.domain.PolicyStage
import com.finaxis.platform.lending.domain.StageRejectionRule
import com.finaxis.platform.lending.domain.StageScope
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.NotEmpty
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

private const val MAX_STAGES = 40

/** A whole version of a policy; the first of a new code creates the policy. */
data class ProposeLoanApprovalPolicyRequest(
    @field:NotNull
    @field:Schema(example = "STANDARD", description = "What the versions of one policy share.")
    val code: String?,
    @field:NotNull
    @field:Schema(example = "Standard loans")
    val name: String?,
    @field:NotNull
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val effectiveFrom: LocalDate?,
    @field:NotEmpty
    @field:Size(max = MAX_STAGES)
    val stages: List<@Valid LoanPolicyStageRequest>?,
) {
    internal fun toTerms() =
        LoanPolicyTerms(
            code = checkNotNull(code),
            name = checkNotNull(name),
            effectiveFrom = checkNotNull(effectiveFrom),
            stages = checkNotNull(stages).map { it.toStage() },
        )
}

/** One stage: for which applications it applies, and what it asks for. */
data class LoanPolicyStageRequest(
    @field:NotNull
    @field:Schema(description = "Its place, 1 to 20. Stages of one place have separate bands.")
    val sequence: Int?,
    @field:NotNull
    val stageType: LoanStageType?,
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "0", description = "The stage applies above this; zero if left out.")
    val bandFrom: String?,
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "500000", description = "Up to and with this; open if left out.")
    val bandTo: String?,
    @field:Schema(description = "It applies when the application has one of these; always if none.")
    val flags: Set<LoanFlag>?,
    @field:NotNull
    @field:Schema(description = "Where its people hold the permission.")
    val scope: StageScope?,
    @field:NotNull
    @field:Schema(description = "How many people decide, 1 to 15.")
    val quorum: Int?,
    @field:Schema(description = "ANY_REJECTS if left out.")
    val rejectionRule: StageRejectionRule?,
    @field:Schema(description = "May approve against a failed rule of the society's own.")
    val mayOverrideAppraisal: Boolean?,
) {
    internal fun toStage() =
        PolicyStage(
            sequence = checkNotNull(sequence),
            type = checkNotNull(stageType),
            band = AmountBand(bandFrom?.toBigDecimal() ?: BigDecimal.ZERO, bandTo?.toBigDecimal()),
            flags = flags.orEmpty(),
            scope = checkNotNull(scope),
            quorum = checkNotNull(quorum),
            rejectionRule = rejectionRule ?: StageRejectionRule.ANY_REJECTS,
            mayOverrideAppraisal = mayOverrideAppraisal ?: false,
        )
}

/** One stage of a version; amounts are strings of the version's currency. */
data class LoanPolicyStageResponse(
    val sequence: Int,
    val stageType: LoanStageType,
    val bandFrom: String,
    val bandTo: String?,
    val flags: List<LoanFlag>,
    val scope: StageScope,
    val quorum: Int,
    val rejectionRule: StageRejectionRule,
    @field:Schema(description = "Whether the authority limit of each person counts.")
    val usesAuthorityLimit: Boolean,
    val mayOverrideAppraisal: Boolean,
)

/** One version of a policy that says who approves which loans. */
data class LoanApprovalPolicyResponse(
    val id: UUID,
    val code: String,
    val name: String,
    val versionNumber: Int,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val effectiveFrom: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val effectiveTo: LocalDate?,
    val currencyCode: String,
    val stages: List<LoanPolicyStageResponse>,
    val decision: DecisionResponse,
    val rowVersion: Long,
)

/** The stages one loan would go through, in order. */
data class LoanPolicyRouteResponse(
    val currencyCode: String,
    val stages: List<LoanPolicyStageResponse>,
)

internal fun LoanApprovalPolicy.toResponse() =
    LoanApprovalPolicyResponse(
        id = id,
        code = terms.code,
        name = terms.name,
        versionNumber = versionNumber,
        effectiveFrom = terms.effectiveFrom,
        effectiveTo = effectiveTo,
        currencyCode = currencyCode,
        stages = terms.stages.map { it.toResponse(currencyCode) },
        decision = decision.toResponse(),
        rowVersion = rowVersion,
    )

internal fun PolicyStage.toResponse(currencyCode: String) =
    LoanPolicyStageResponse(
        sequence = sequence,
        stageType = type,
        bandFrom = band.above.inCurrency(currencyCode),
        bandTo = band.upTo?.inCurrency(currencyCode),
        flags = flags.sorted(),
        scope = scope,
        quorum = quorum,
        rejectionRule = rejectionRule,
        usesAuthorityLimit = type.usesAuthorityLimit,
        mayOverrideAppraisal = mayOverrideAppraisal,
    )

internal fun LoanRoute.toResponse() =
    LoanPolicyRouteResponse(
        currencyCode = currencyCode,
        stages = stages.map { it.toResponse(currencyCode) },
    )
