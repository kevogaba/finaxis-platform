package com.finaxis.platform.creditrisk.adapter.inbound.web.dto

import com.finaxis.platform.creditrisk.application.guarantee.Guarantee
import com.finaxis.platform.creditrisk.application.guarantee.GuaranteeDetail
import com.finaxis.platform.creditrisk.application.guarantee.GuaranteeProposal
import com.finaxis.platform.creditrisk.application.guarantee.GuaranteeView
import com.finaxis.platform.creditrisk.application.guarantee.GuarantorAsk
import com.finaxis.platform.creditrisk.domain.GuaranteeAmounts
import com.finaxis.platform.creditrisk.domain.GuaranteeMovementType
import com.finaxis.platform.creditrisk.domain.GuaranteeStatus
import com.finaxis.platform.lending.GuaranteeReleaseRule
import com.finaxis.platform.lending.SecuredLoan
import com.finaxis.platform.lending.SecuredLoanPhase
import com.finaxis.platform.member.AcknowledgementStatus
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** An amount as a decimal string: up to 17 digits before the point and 6 after it. */
internal const val AMOUNT_PATTERN = "^\\d{1,17}(\\.\\d{1,6})?$"

/** Who is asked to stand for a loan, and for how much. */
data class RequestGuaranteeRequest(
    @field:NotNull
    val guarantorMemberId: UUID?,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "25000.00", description = "At most what the member has free now.")
    val amount: String?,
) {
    override fun toString(): String = "RequestGuaranteeRequest()"

    internal fun toAsk() =
        GuarantorAsk(checkNotNull(guarantorMemberId), checkNotNull(amount).toBigDecimal())
}

/** What an act on a guarantee answers. */
data class GuaranteeChangeResponse(
    val id: UUID,
    val status: GuaranteeStatus,
    val rowVersion: Long,
)

/** Who proposed a change of guarantor and who approved it. */
data class GuaranteeProposalResponse(
    val proposedBy: UUID,
    val proposedAt: OffsetDateTime,
    val approvedBy: UUID?,
    val approvedAt: OffsetDateTime?,
    @field:Schema(description = "Whether the proposer approved it themselves.")
    val selfApproved: Boolean,
)

/** One guarantee. */
data class GuaranteeResponse(
    val id: UUID,
    val guarantorMemberId: UUID,
    val borrowerMemberId: UUID,
    val loanApplicationId: UUID?,
    val loanId: UUID?,
    val branchId: UUID,
    val currencyCode: String,
    @field:Schema(description = "What the guarantor is asked to stand for. It never changes.")
    val amount: String,
    val releaseRule: GuaranteeReleaseRule,
    val status: GuaranteeStatus,
    @field:Schema(description = "Whether the guarantor agreed; null for one from the old books.")
    val consent: AcknowledgementStatus?,
    @field:Schema(description = "The request the guarantor answers, by code or signed form.")
    val memberAcknowledgementId: UUID?,
    @field:Schema(description = "What the guarantor stands for now.")
    val exposure: String,
    @field:Schema(description = "What of the exposure no hold covers.")
    val shortfall: String,
    val replacesGuaranteeId: UUID?,
    val proposal: GuaranteeProposalResponse?,
    val activatedOn: LocalDate?,
    val endedOn: LocalDate?,
    val createdAt: OffsetDateTime,
    val rowVersion: Long,
)

/** What a guarantor has to be told of the loan before they agree. */
data class GuaranteedLoanResponse(
    @field:Schema(description = "The number of the loan, or of the application.")
    val number: String,
    val phase: SecuredLoanPhase,
    @field:Schema(description = "The principal owed, or what is asked for while nothing is.")
    val principal: String,
    @field:Schema(description = "In percent a year.")
    val annualRate: BigDecimal,
    val instalments: Int,
)

/** What a guarantee holds of one account. */
data class GuaranteeLienResponse(
    val depositAccountId: UUID,
    val amount: String,
)

/** One change of what a guarantee stands for. */
data class GuaranteeMovementResponse(
    val type: GuaranteeMovementType,
    val amount: String,
    val exposureAfter: String,
    val valueDate: LocalDate,
)

/** A guarantee with its loan, what it holds and how it changed. */
data class GuaranteeDetailResponse(
    val guarantee: GuaranteeResponse,
    val loan: GuaranteedLoanResponse,
    val liens: List<GuaranteeLienResponse>,
    @field:Schema(description = "The oldest first.")
    val movements: List<GuaranteeMovementResponse>,
)

internal fun Guarantee.toChange() = GuaranteeChangeResponse(id, status, rowVersion)

internal fun GuaranteeView.toResponse(): GuaranteeResponse {
    val terms = guarantee.terms
    return GuaranteeResponse(
        id = guarantee.id,
        guarantorMemberId = terms.guarantorId,
        borrowerMemberId = terms.borrowerId,
        loanApplicationId = guarantee.credit.applicationId,
        loanId = guarantee.credit.loanId,
        branchId = terms.branchId,
        currencyCode = terms.currencyCode,
        amount = terms.amount.inCurrency(terms.currencyCode),
        releaseRule = terms.releaseRule,
        status = guarantee.status,
        consent = consent,
        memberAcknowledgementId = guarantee.acknowledgementId,
        exposure = guarantee.exposure.amount.inCurrency(terms.currencyCode),
        shortfall = guarantee.exposure.shortfall.inCurrency(terms.currencyCode),
        replacesGuaranteeId = terms.replacesId,
        proposal = guarantee.proposal?.toResponse(),
        activatedOn = guarantee.activatedOn,
        endedOn = guarantee.endedOn,
        createdAt = guarantee.createdAt.atUtc(),
        rowVersion = guarantee.rowVersion,
    )
}

internal fun GuaranteeDetail.toResponse(): GuaranteeDetailResponse {
    val currency = view.guarantee.terms.currencyCode
    return GuaranteeDetailResponse(
        guarantee = view.toResponse(),
        loan = loan.toResponse(),
        liens =
            liens.map {
                GuaranteeLienResponse(
                    it.depositAccountId,
                    it.amount.inCurrency(currency),
                )
            },
        movements =
            movements.map {
                GuaranteeMovementResponse(
                    type = it.type,
                    amount = it.amount.inCurrency(currency),
                    exposureAfter = it.exposureAfter.inCurrency(currency),
                    valueDate = it.valueDate,
                )
            },
    )
}

private fun SecuredLoan.toResponse() =
    GuaranteedLoanResponse(
        number = number,
        phase = phase,
        principal = principal.inCurrency(currencyCode),
        annualRate = annualRate,
        instalments = instalments,
    )

private fun GuaranteeProposal.toResponse() =
    GuaranteeProposalResponse(
        proposedBy = proposedBy,
        proposedAt = proposedAt.atUtc(),
        approvedBy = approvedBy,
        approvedAt = approvedAt?.atUtc(),
        selfApproved = selfApproved,
    )

private fun Instant.atUtc(): OffsetDateTime = OffsetDateTime.ofInstant(this, ZoneOffset.UTC)

private fun BigDecimal.inCurrency(currencyCode: String): String =
    GuaranteeAmounts.atMinorUnit(this, currencyCode).toPlainString()
