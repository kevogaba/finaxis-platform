package com.finaxis.platform.lending.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.lending.application.applications.DecideLoanCommand
import com.finaxis.platform.lending.application.applications.LoanApplicationTarget
import com.finaxis.platform.lending.application.query.AppraisalDetail
import com.finaxis.platform.lending.domain.AppraisalCheck
import com.finaxis.platform.lending.domain.AppraisalFigures
import com.finaxis.platform.lending.domain.AppraisalFinding
import com.finaxis.platform.lending.domain.AppraisalRules
import com.finaxis.platform.lending.domain.DecisionOutcome
import com.finaxis.platform.lending.domain.GivenDecision
import com.finaxis.platform.lending.domain.LimitSource
import com.finaxis.platform.lending.domain.LoanDecision
import com.finaxis.platform.lending.domain.LoanRefusalCode
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

private const val MAX_RULES = 10

/** What a person says at the open stage of an application. */
data class DecideLoanRequest(
    @field:NotNull
    @field:Min(0)
    val rowVersion: Long?,
    @field:NotNull
    @field:Schema(
        description =
            "CONFIRM at a stage of the product, RECOMMEND at a recommendation, APPROVE at the " +
                "others; REJECT ends the application, RETURN makes it a draft again.",
    )
    val outcome: DecisionOutcome?,
    @field:Pattern(regexp = AMOUNT_PATTERN, message = "must be an amount such as 1500.00")
    @field:Schema(description = "Less than the amount on the table; it stays when left out.")
    val amount: String? = null,
    @field:NotNull
    @field:Schema(description = "That you are neither the applicant nor related to them.")
    val noInterestDeclared: Boolean?,
    @field:Size(max = MAX_RULES)
    @field:Schema(description = "The rules the appraisal fails and you approve against.")
    val overriddenRules: Set<AppraisalCheck>? = null,
    @field:Schema(
        description =
            "1 to 500 characters; needed to refuse, to return, to lower the amount and to " +
                "approve against a rule.",
    )
    val reason: String? = null,
    @field:Schema(description = "Why it is refused, for REJECT only.")
    val refusalCode: LoanRefusalCode? = null,
) {
    override fun toString(): String = "DecideLoanRequest(outcome=$outcome)"
}

/** What one person decided at a stage. */
data class LoanDecisionResponse(
    val decidedBy: UUID,
    val decidedAt: OffsetDateTime,
    val outcome: DecisionOutcome,
    @field:Schema(description = "What they agreed to, or had before them.")
    val amount: String,
    val overriddenRules: List<AppraisalCheck>,
    val reason: String?,
)

/** An appraisal with the figures it goes by. */
data class LoanAppraisalResponse(
    @field:Schema(description = "Whether it was worked out just now and is not on record.")
    val provisional: Boolean,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val appraisedOn: LocalDate,
    val appraisedBy: UUID?,
    val bylawVersionId: UUID,
    val regulatoryPackVersionId: UUID,
    val currencyCode: String,
    val passed: Boolean,
    val findings: List<AppraisalFindingResponse>,
    val figures: AppraisalFiguresResponse,
    @field:Schema(description = "What the member would owe from the first day.")
    val principal: String,
    @field:Schema(description = "The most that is due in one calendar month.")
    val monthlyInstalment: String,
)

/** What came of one rule. */
data class AppraisalFindingResponse(
    val rule: AppraisalCheck,
    @field:Schema(description = "A multiple, a percent, months, an amount or loans.")
    val limit: String?,
    val source: LimitSource,
    val passed: Boolean,
    @field:Schema(description = "Whether a stage that may do so can approve against it.")
    val overridable: Boolean,
)

/** What is known of the applicant and the society. */
data class AppraisalFiguresResponse(
    val monthlyIncome: String?,
    val monthlyDeductions: String,
    @field:Schema(description = "What the applicant pays others for loans in a month.")
    val otherInstalments: String,
    @field:Schema(description = "Their deposits that cannot be withdrawn.")
    val deposits: String,
    val shareCapital: String,
    val membershipMonths: Int,
    @field:Schema(description = "What they owe the society for loans already.")
    val outstandingLoans: String,
    val loanInstalments: String,
    val loansOfProduct: Int,
    val inDefault: Boolean,
    val coreCapital: String,
)

internal fun DecideLoanRequest.toCommand(id: UUID) =
    DecideLoanCommand(
        target = LoanApplicationTarget(id, checkNotNull(rowVersion)),
        given =
            GivenDecision(
                outcome = checkNotNull(outcome),
                amount = amount?.toBigDecimal(),
                overridden = overriddenRules.orEmpty(),
                refusalCode = refusalCode,
            ),
        noInterestDeclared = checkNotNull(noInterestDeclared),
        reason = reason,
    )

internal fun LoanDecision.toResponse(currencyCode: String) =
    LoanDecisionResponse(
        decidedBy = decidedBy,
        decidedAt = decidedAt.atUtc(),
        outcome = outcome,
        amount = amount.inCurrency(currencyCode),
        overriddenRules = overridden.sorted(),
        reason = reason,
    )

internal fun AppraisalDetail.toResponse(): LoanAppraisalResponse {
    val currencyCode = application.currencyCode
    val loan = AppraisalRules.loanOf(quote)
    return LoanAppraisalResponse(
        provisional = provisional,
        appraisedOn = appraisal.appraisedOn,
        appraisedBy = application.review.appraisedBy.takeUnless { provisional },
        bylawVersionId = appraisal.policyVersionId,
        regulatoryPackVersionId = appraisal.packVersionId,
        currencyCode = currencyCode,
        passed = appraisal.failed.isEmpty(),
        findings = appraisal.findings.map { it.toResponse(currencyCode) },
        figures = figures.toResponse(currencyCode),
        principal = loan.principal.inCurrency(currencyCode),
        monthlyInstalment = loan.monthlyInstalment.inCurrency(currencyCode),
    )
}

private fun AppraisalFinding.toResponse(currencyCode: String) =
    AppraisalFindingResponse(
        rule = asked.check,
        limit =
            asked.limit?.let {
                if (asked.check == AppraisalCheck.SHARES) {
                    it.inCurrency(currencyCode)
                } else {
                    it.asNumber()
                }
            },
        source = asked.source,
        passed = passed,
        overridable = asked.check.overridable,
    )

private fun AppraisalFigures.toResponse(currencyCode: String) =
    AppraisalFiguresResponse(
        monthlyIncome = monthlyIncome?.inCurrency(currencyCode),
        monthlyDeductions = monthlyDeductions.inCurrency(currencyCode),
        otherInstalments = otherInstalments.inCurrency(currencyCode),
        deposits = deposits.inCurrency(currencyCode),
        shareCapital = shareCapital.inCurrency(currencyCode),
        membershipMonths = membershipMonths,
        outstandingLoans = loans.outstanding.inCurrency(currencyCode),
        loanInstalments = loans.monthlyInstalments.inCurrency(currencyCode),
        loansOfProduct = loans.ofProduct,
        inDefault = loans.inDefault,
        coreCapital = coreCapital.inCurrency(currencyCode),
    )
