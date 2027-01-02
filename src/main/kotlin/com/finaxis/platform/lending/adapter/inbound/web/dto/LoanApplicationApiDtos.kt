package com.finaxis.platform.lending.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.lending.application.applications.AmendLoanApplicationCommand
import com.finaxis.platform.lending.application.applications.LoanApplication
import com.finaxis.platform.lending.application.applications.LoanApplicationErrors
import com.finaxis.platform.lending.application.applications.LoanApplicationTarget
import com.finaxis.platform.lending.application.applications.RouteStage
import com.finaxis.platform.lending.application.applications.StartLoanApplicationCommand
import com.finaxis.platform.lending.application.invalid
import com.finaxis.platform.lending.application.query.ListedLoanApplication
import com.finaxis.platform.lending.application.query.LoanApplicationDetail
import com.finaxis.platform.lending.domain.AcceptanceMethod
import com.finaxis.platform.lending.domain.ApplicantFinances
import com.finaxis.platform.lending.domain.LoanApplicationKind
import com.finaxis.platform.lending.domain.LoanApplicationStatus
import com.finaxis.platform.lending.domain.LoanChange
import com.finaxis.platform.lending.domain.LoanFlag
import com.finaxis.platform.lending.domain.LoanRefusalCode
import com.finaxis.platform.lending.domain.LoanRequest
import com.finaxis.platform.lending.domain.MaritalStatus
import com.finaxis.platform.lending.domain.OtherLoan
import com.finaxis.platform.lending.domain.RouteStageStatus
import com.finaxis.platform.lending.domain.RouteStageType
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

private const val AMOUNT_MESSAGE = "must be an amount such as 1500.00"
private const val MAX_OTHER_LOANS = 50
private const val MAX_INSTALMENTS = 3650L

/** What the applicant earns, spends, owns and owes. */
data class ApplicantFinancesRequest(
    val maritalStatus: MaritalStatus? = null,
    @field:Min(0)
    val dependants: Int? = null,
    @field:Pattern(regexp = AMOUNT_PATTERN, message = AMOUNT_MESSAGE)
    val monthlyIncome: String? = null,
    @field:Pattern(regexp = AMOUNT_PATTERN, message = AMOUNT_MESSAGE)
    @field:Schema(description = "What the employer takes off the pay, taxes included.")
    val monthlyDeductions: String? = null,
    @field:Pattern(regexp = AMOUNT_PATTERN, message = AMOUNT_MESSAGE)
    val monthlyExpenses: String? = null,
    @field:Pattern(regexp = AMOUNT_PATTERN, message = AMOUNT_MESSAGE)
    val assetsValue: String? = null,
    @field:Size(max = MAX_OTHER_LOANS)
    @field:Schema(description = "Loans from others. An empty list says that there are none.")
    val otherLoans: List<@Valid OtherLoanRequest>? = null,
) {
    override fun toString(): String = "ApplicantFinancesRequest([redacted])"
}

/** A loan from somebody else. */
data class OtherLoanRequest(
    @field:NotBlank
    val lender: String?,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN, message = AMOUNT_MESSAGE)
    val outstanding: String?,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN, message = AMOUNT_MESSAGE)
    val monthlyInstalment: String?,
) {
    override fun toString(): String = "OtherLoanRequest([redacted])"
}

/** What an application says. */
data class LoanApplicationAnswers(
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN, message = AMOUNT_MESSAGE)
    val amount: String?,
    @field:NotNull
    @field:Min(1)
    @field:Max(MAX_INSTALMENTS)
    val instalments: Int?,
    @field:Schema(description = "What the money is for: at most 500 characters.")
    val purpose: String? = null,
    @field:Schema(description = "A code of the society's own list.", example = "AGRICULTURE")
    val economicSector: String? = null,
    @field:Schema(
        description = "Whether the applicant leads the society, works for it or is related.",
    )
    val insiderDeclared: Boolean? = null,
    @field:Schema(description = "Whether the applicant agrees to the use of credit information.")
    val creditConsent: Boolean? = null,
    @field:Valid
    @field:Schema(description = "Left out, what was stated before stays.")
    val finances: ApplicantFinancesRequest? = null,
) {
    override fun toString(): String = "LoanApplicationAnswers([redacted])"
}

/** An application to write down. */
data class StartLoanApplicationRequest(
    @field:NotNull
    val memberId: UUID?,
    @field:NotNull
    val loanProductId: UUID?,
    @field:NotNull
    @field:Valid
    val answers: LoanApplicationAnswers?,
    @field:Schema(
        description =
            "TOP_UP and REFINANCE are new loans that pay off an earlier one; RESCHEDULE and " +
                "RESTRUCTURE give a running loan another schedule.",
    )
    val kind: LoanApplicationKind = LoanApplicationKind.NEW,
    @field:Schema(description = "The running loan it is about; left out for NEW alone.")
    val changesLoanId: UUID? = null,
)

/** What a draft is to say from now on. */
data class AmendLoanApplicationRequest(
    @field:NotNull
    @field:Min(0)
    val rowVersion: Long?,
    @field:NotNull
    @field:Valid
    val answers: LoanApplicationAnswers?,
)

/** The version of the application the caller read. */
data class LoanApplicationVersionRequest(
    @field:NotNull
    @field:Min(0)
    val rowVersion: Long?,
)

/** Why the applicant takes an application back. */
data class WithdrawLoanApplicationRequest(
    @field:NotNull
    @field:Min(0)
    val rowVersion: Long?,
    @field:Schema(description = "1 to 500 characters.")
    val reason: String?,
)

/** One application, without the applicant's finances. */
data class LoanApplicationResponse(
    val id: UUID,
    val applicationNumber: Long,
    val kind: LoanApplicationKind,
    @field:Schema(description = "The running loan it pays off or gives another schedule.")
    val changesLoanId: UUID?,
    val memberId: UUID,
    val branchId: UUID,
    val loanProductId: UUID,
    val loanProductName: String,
    val loanProductVersionId: UUID,
    val currencyCode: String,
    val requestedAmount: String,
    val instalments: Int,
    val purpose: String?,
    val economicSector: String?,
    val insiderDeclared: Boolean?,
    val creditConsent: Boolean?,
    val status: LoanApplicationStatus,
    val statusReason: String?,
    @field:Schema(description = "How often it was submitted.")
    val round: Int,
    val flags: List<LoanFlag>,
    val capturedBy: UUID?,
    val capturedAt: OffsetDateTime,
    val submittedBy: UUID?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val submittedOn: LocalDate?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(
        description = "The day by which the law wants a decision.",
        example = DATE_EXAMPLE,
        type = "string",
    )
    val decideBy: LocalDate?,
    @field:Schema(description = "What was approved, or agreed so far when it is less.")
    val approvedAmount: String?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(
        description = "The day it was approved or refused.",
        example = DATE_EXAMPLE,
        type = "string",
    )
    val decidedOn: LocalDate?,
    val refusalCode: LoanRefusalCode?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(
        description = "The last day on which the offer can be accepted.",
        example = DATE_EXAMPLE,
        type = "string",
    )
    val offerExpiresOn: LocalDate?,
    @field:Schema(description = "How the offer was accepted; null until it is.")
    val acceptanceMethod: AcceptanceMethod?,
    val acceptedAt: OffsetDateTime?,
    val acceptanceRecordedBy: UUID?,
    @field:Schema(description = "The members who signed for a joint, group or corporate one.")
    val signedByMemberIds: List<UUID>,
    val rowVersion: Long,
)

/** One application with its route. */
data class LoanApplicationDetailResponse(
    val application: LoanApplicationResponse,
    @field:Schema(description = "The stages of every round, in order.")
    val stages: List<RouteStageResponse>,
)

/** One stage of a route. */
data class RouteStageResponse(
    val id: UUID,
    val round: Int,
    val sequence: Int,
    val stageType: RouteStageType,
    @field:Schema(description = "How many people have to agree.")
    val quorum: Int,
    val status: RouteStageStatus,
    val openedAt: OffsetDateTime?,
    val closedAt: OffsetDateTime?,
    @field:Schema(description = "What was decided at it, the first one first.")
    val decisions: List<LoanDecisionResponse>,
)

/** What the applicant said of their finances. */
data class ApplicantFinancesResponse(
    val currencyCode: String,
    val maritalStatus: MaritalStatus?,
    val dependants: Int?,
    val monthlyIncome: String?,
    val monthlyDeductions: String?,
    val monthlyExpenses: String?,
    val assetsValue: String?,
    val otherLoans: List<OtherLoanResponse>?,
)

/** A loan from somebody else. */
data class OtherLoanResponse(
    val lender: String,
    val outstanding: String,
    val monthlyInstalment: String,
)

internal fun StartLoanApplicationRequest.toCommand(): StartLoanApplicationCommand {
    val said = checkNotNull(answers)
    return StartLoanApplicationCommand(
        memberId = checkNotNull(memberId),
        productId = checkNotNull(loanProductId),
        request = said.toRequest(),
        finances = said.finances?.toFinances(),
        change = changeOf(kind, changesLoanId),
    )
}

/** An application is about a running loan exactly when its kind is one that changes a loan. */
private fun changeOf(
    kind: LoanApplicationKind,
    loanId: UUID?,
): LoanChange? {
    if ((kind == LoanApplicationKind.NEW) != (loanId == null)) {
        invalid(
            LoanApplicationErrors.CHANGED_LOAN_INVALID,
            "Name the loan to change, and only where one is to change.",
            "changes_loan_id",
        )
    }
    return loanId?.let { LoanChange(kind, it) }
}

internal fun AmendLoanApplicationRequest.toCommand(id: UUID): AmendLoanApplicationCommand {
    val said = checkNotNull(answers)
    return AmendLoanApplicationCommand(
        target = LoanApplicationTarget(id, checkNotNull(rowVersion)),
        request = said.toRequest(),
        finances = said.finances?.toFinances(),
    )
}

private fun LoanApplicationAnswers.toRequest() =
    LoanRequest(
        amount = checkNotNull(amount).toBigDecimal(),
        instalments = checkNotNull(instalments),
        purpose = purpose,
        economicSector = economicSector,
        insiderDeclared = insiderDeclared,
        creditConsent = creditConsent,
    )

private fun ApplicantFinancesRequest.toFinances() =
    ApplicantFinances(
        maritalStatus = maritalStatus,
        dependants = dependants,
        monthlyIncome = monthlyIncome?.toBigDecimal(),
        monthlyDeductions = monthlyDeductions?.toBigDecimal(),
        monthlyExpenses = monthlyExpenses?.toBigDecimal(),
        assetsValue = assetsValue?.toBigDecimal(),
        otherLoans =
            otherLoans?.map {
                OtherLoan(
                    lender = checkNotNull(it.lender),
                    outstanding = checkNotNull(it.outstanding).toBigDecimal(),
                    monthlyInstalment = checkNotNull(it.monthlyInstalment).toBigDecimal(),
                )
            },
    )

internal fun LoanApplication.toChange() =
    LendingChangeResponse(id = id, status = status.name, rowVersion = rowVersion)

internal fun ListedLoanApplication.toResponse() =
    with(application) {
        LoanApplicationResponse(
            id = id,
            applicationNumber = number,
            kind = kind,
            changesLoanId = change?.loanId,
            memberId = memberId,
            branchId = branchId,
            loanProductId = product.productId,
            loanProductName = product.name,
            loanProductVersionId = productVersionId,
            currencyCode = currencyCode,
            requestedAmount = request.amount.inCurrency(currencyCode),
            instalments = request.instalments,
            purpose = request.purpose,
            economicSector = request.economicSector,
            insiderDeclared = request.insiderDeclared,
            creditConsent = request.creditConsent,
            status = status,
            statusReason = statusReason,
            round = round,
            flags = flags.sorted(),
            capturedBy = capturedBy,
            capturedAt = createdAt.atUtc(),
            submittedBy = submission?.submittedBy,
            submittedOn = submission?.submittedOn,
            decideBy = submission?.decideBy,
            approvedAmount = review.approvedAmount?.inCurrency(currencyCode),
            decidedOn = review.decidedOn,
            refusalCode = review.refusalCode,
            offerExpiresOn = offer?.expiresOn,
            acceptanceMethod = acceptance?.method,
            acceptedAt = acceptance?.acceptedAt?.atUtc(),
            acceptanceRecordedBy = acceptance?.recordedBy,
            signedByMemberIds = acceptance?.signedByMemberIds.orEmpty().sorted(),
            rowVersion = rowVersion,
        )
    }

internal fun LoanApplicationDetail.toResponse() =
    LoanApplicationDetailResponse(
        ListedLoanApplication(application, product).toResponse(),
        stages.map { stage ->
            stage.toResponse(
                decisions[stage.id].orEmpty().map { it.toResponse(application.currencyCode) },
            )
        },
    )

private fun RouteStage.toResponse(decisions: List<LoanDecisionResponse>) =
    RouteStageResponse(
        id = id,
        round = round,
        sequence = sequence,
        stageType = type,
        quorum = quorum,
        status = status,
        openedAt = openedAt?.atUtc(),
        closedAt = closedAt?.atUtc(),
        decisions = decisions,
    )

internal fun ApplicantFinances.toResponse(currencyCode: String) =
    ApplicantFinancesResponse(
        currencyCode = currencyCode,
        maritalStatus = maritalStatus,
        dependants = dependants,
        monthlyIncome = monthlyIncome?.inCurrency(currencyCode),
        monthlyDeductions = monthlyDeductions?.inCurrency(currencyCode),
        monthlyExpenses = monthlyExpenses?.inCurrency(currencyCode),
        assetsValue = assetsValue?.inCurrency(currencyCode),
        otherLoans =
            otherLoans?.map {
                OtherLoanResponse(
                    lender = it.lender,
                    outstanding = it.outstanding.inCurrency(currencyCode),
                    monthlyInstalment = it.monthlyInstalment.inCurrency(currencyCode),
                )
            },
    )
