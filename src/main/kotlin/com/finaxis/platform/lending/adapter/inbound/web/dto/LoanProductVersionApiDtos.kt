package com.finaxis.platform.lending.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.lending.GuaranteeReleaseRule
import com.finaxis.platform.lending.application.product.LoanProductVersion
import com.finaxis.platform.lending.domain.LoanTerms
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.time.LocalDate
import java.util.UUID

private const val MAX_CHARGES = 20
private const val MAX_SECURITY = 10

/** A whole version of the terms of a product; every amount is in its currency. */
data class LoanTermsDto(
    @field:NotNull
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val effectiveFrom: LocalDate?,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "5000")
    val amountMin: String?,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "2000000")
    val amountMax: String?,
    @field:NotNull
    @field:Valid
    val interest: LoanInterestDto?,
    @field:NotNull
    @field:Valid
    val repayment: LoanRepaymentDto?,
    @field:NotNull
    @field:Valid
    val appraisal: LoanAppraisalDto?,
    @field:Size(max = MAX_SECURITY)
    val security: List<@Valid LoanSecurityDto>?,
    @field:Size(max = MAX_CHARGES)
    val charges: List<@Valid LoanChargeDto>?,
    @field:Valid
    @field:Schema(description = "Paying late costs nothing if left out.")
    val penalty: LoanPenaltyDto?,
    @field:NotNull
    @field:Valid
    val offer: LoanOfferDto?,
    val topUpAllowed: Boolean?,
    @field:Schema(description = "Whether a loan may be paid out in parts.")
    val tranchesAllowed: Boolean?,
    @field:Schema(description = "The Authority's approval, where the law asks for one.")
    val authorityApprovalReference: String?,
    @field:NotNull
    @field:Schema(description = "An approved account mapping set.")
    val mappingSetId: UUID?,
    @field:NotNull
    @field:Schema(description = "Any version of the policy; the one in force is what applies.")
    val approvalPolicyId: UUID?,
    @field:Schema(
        description =
            "Whether guarantees fall with the principal, which is the default, or end with the " +
                "loan.",
    )
    val guaranteeReleaseRule: GuaranteeReleaseRule?,
) {
    internal fun toTerms() =
        LoanTerms(
            effectiveFrom = checkNotNull(effectiveFrom),
            amountMin = checkNotNull(amountMin).toBigDecimal(),
            amountMax = checkNotNull(amountMax).toBigDecimal(),
            interest = checkNotNull(interest).toTerms(),
            repayment = checkNotNull(repayment).toTerms(),
            appraisal = checkNotNull(appraisal).toTerms(),
            security = security.orEmpty().map { it.toRequirement() },
            charges = charges.orEmpty().map { it.toCharge() },
            penalty = penalty?.toRule(),
            offer = checkNotNull(offer).toTerms(),
            topUpAllowed = topUpAllowed ?: false,
            tranchesAllowed = tranchesAllowed ?: false,
            authorityApprovalReference = authorityApprovalReference,
            mappingSetId = checkNotNull(mappingSetId),
            approvalPolicyId = checkNotNull(approvalPolicyId),
            guaranteeReleaseRule = guaranteeReleaseRule ?: GuaranteeReleaseRule.PRO_RATA,
        )
}

/** One version of the terms of a loan product, stated as it is proposed. */
data class LoanProductVersionResponse(
    val id: UUID,
    val loanProductId: UUID,
    val versionNumber: Int,
    val currencyCode: String,
    val terms: LoanTermsDto,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val effectiveTo: LocalDate?,
    val decision: DecisionResponse,
    val rowVersion: Long,
)

internal fun LoanProductVersion.toResponse() =
    LoanProductVersionResponse(
        id = id,
        loanProductId = productId,
        versionNumber = versionNumber,
        currencyCode = currencyCode,
        terms = terms.toText(currencyCode),
        effectiveTo = effectiveTo,
        decision = decision.toResponse(),
        rowVersion = rowVersion,
    )
