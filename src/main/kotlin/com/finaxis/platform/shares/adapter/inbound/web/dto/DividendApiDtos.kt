package com.finaxis.platform.shares.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.shares.application.dividend.DividendAllocation
import com.finaxis.platform.shares.application.dividend.DividendDecision
import com.finaxis.platform.shares.application.dividend.DividendDeclaration
import com.finaxis.platform.shares.application.dividend.DividendRate
import com.finaxis.platform.shares.application.query.DividendDeclarationView
import com.finaxis.platform.shares.domain.DividendAllocationStatus
import com.finaxis.platform.shares.domain.DividendBasis
import com.finaxis.platform.shares.domain.DividendDeclarationStatus
import com.finaxis.platform.shares.domain.DividendEligibility
import com.finaxis.platform.shares.domain.DividendPayoutRoute
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

private const val MAX_RATES = 50
private const val MAX_REFERENCE = 200
private const val MAX_REASON = 500
private const val RATE_PATTERN = "^\\d{1,3}(\\.\\d{1,4})?$"

/** The rate resolved for one product. */
data class DividendRateRequest(
    @field:NotNull
    val shareProductId: UUID?,
    @field:NotNull
    @field:Pattern(regexp = RATE_PATTERN)
    @field:Schema(example = "8.5", description = "A percentage of the amount paid, 0 to 100.")
    val ratePercent: String?,
)

/** A dividend to declare out of a posted appropriation. */
data class DeclareDividendRequest(
    @field:NotNull
    @field:Schema(description = "A POSTED surplus appropriation with a dividend line.")
    val appropriationId: UUID?,
    @field:NotNull
    @field:Size(min = 1, max = MAX_RATES)
    @field:Schema(description = "One rate for each product that earns; any other earns nothing.")
    val rates: List<@Valid DividendRateRequest>?,
)

/** The whole set of rates of a draft. */
data class SetDividendRatesRequest(
    @field:NotNull
    @field:Size(min = 1, max = MAX_RATES)
    val rates: List<@Valid DividendRateRequest>?,
)

/** What a submission states. */
data class SubmitDividendRequest(
    @field:Size(min = 1, max = MAX_REFERENCE)
    @field:Schema(
        example = "SASRA/DIV/2027/014",
        description = "The regulator's approval, where the regulatory pack asks for one.",
    )
    val regulatorApprovalReference: String?,
)

/** Why a dividend is returned or reversed. */
data class DividendReasonRequest(
    @field:NotBlank
    @field:Size(max = MAX_REASON)
    val reason: String?,
)

/** The rate of one product, a decimal string. */
data class DividendRateResponse(
    val shareProductId: UUID,
    val ratePercent: String,
)

/** What a write changed: the figures follow once [computing] is false. */
data class DividendDeclarationStateResponse(
    val id: UUID,
    val status: DividendDeclarationStatus,
    val computing: Boolean,
    val rowVersion: Long,
)

/** What the appropriation gives the dividend; the amounts are decimal strings of its currency. */
data class DividendSourceResponse(
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = "31-12-2026", type = "string")
    val yearEndDate: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = "15-03-2027", type = "string")
    val agmDate: LocalDate,
    val currencyCode: String,
    @field:Schema(description = "The most the dividend may come to.")
    val amount: String,
    @field:Schema(
        description =
            "What the dividend leaves in the reserve, negative when it comes to more than was " +
                "set aside; null before the first computation.",
    )
    val residue: String?,
)

/** A dividend declaration. */
data class DividendDeclarationResponse(
    val id: UUID,
    val appropriationId: UUID,
    val status: DividendDeclarationStatus,
    val basis: DividendBasis,
    val eligibility: DividendEligibility,
    val bylawVersionId: UUID,
    val rates: List<DividendRateResponse>,
    @field:Schema(description = "Whether a computation is still to finish; read again shortly.")
    val computing: Boolean,
    @field:Schema(description = "What every account earns before tax; null before the first run.")
    val totalDeclared: String?,
    @field:Schema(description = "Null once the appropriation was reversed.")
    val source: DividendSourceResponse?,
    @field:Schema(description = "Whether a statement of the society's capital is attached.")
    val capitalEvidenceAttached: Boolean,
    val decision: DividendDecisionResponse,
    val createdBy: UUID,
    val createdAt: OffsetDateTime,
    val rowVersion: Long,
)

/** Who took the dividend through which step, and why; null is not yet. */
data class DividendDecisionResponse(
    val regulatorApprovalReference: String?,
    val submittedBy: UUID?,
    val submittedAt: OffsetDateTime?,
    @field:Schema(description = "Why a checker returned it, until it is submitted again.")
    val returnReason: String?,
    val approvedBy: UUID?,
    val approvedAt: OffsetDateTime?,
    @field:Schema(description = "Whether a person who declared or submitted it approved it.")
    val selfApproved: Boolean,
    @field:Schema(example = "5", description = "The tax rate fixed by the approval.")
    val withholdingTaxPercent: String?,
    @field:Schema(description = "Whether it first pays the shares a member is behind with.")
    val deductsShareArrears: Boolean?,
    val reversedBy: UUID?,
    val reversedAt: OffsetDateTime?,
    val reversalReason: String?,
)

/** What one share account earns before tax. */
data class DividendAllocationResponse(
    val id: UUID,
    val shareAccountId: UUID,
    val accountNumber: String,
    val memberId: UUID,
    val shareProductCode: String,
    val currencyCode: String,
    @field:Schema(description = "The balance, or the average of balances, the rate applies to.")
    val basisAmount: String,
    @field:Schema(description = "Rounded down to the currency's minor unit.")
    val gross: String,
    val status: DividendAllocationStatus,
    @field:Schema(description = "Null until the dividend is posted, like the two that follow.")
    val withholdingTax: String?,
    @field:Schema(description = "What goes to the shares the member is behind with.")
    val arrearsToShares: String?,
    @field:Schema(description = "What the member is paid.")
    val net: String?,
    val journalEntryId: UUID?,
    val taxJournalEntryId: UUID?,
    @field:Schema(
        description =
            "Where the dividend went, null while nothing of it was paid. `PAYABLE` means that " +
                "unpaid shares were paid out of it and the society still owes the member the net.",
    )
    val payoutRoute: DividendPayoutRoute?,
)

internal fun DividendRateRequest.toRate() =
    DividendRate(checkNotNull(shareProductId), checkNotNull(ratePercent).toBigDecimal())

internal fun DividendDeclaration.toStateResponse() =
    DividendDeclarationStateResponse(id, status, computing, rowVersion)

internal fun DividendDeclarationView.toResponse() =
    DividendDeclarationResponse(
        id = declaration.id,
        appropriationId = declaration.appropriationId,
        status = declaration.status,
        basis = declaration.terms.basis,
        eligibility = declaration.terms.eligibility,
        bylawVersionId = declaration.terms.bylawVersionId,
        rates =
            rates.map {
                DividendRateResponse(
                    it.shareProductId,
                    it.ratePercent.stripTrailingZeros().toPlainString(),
                )
            },
        computing = declaration.computing,
        totalDeclared =
            declaration.totalDeclared?.let {
                source?.run { it.inCurrency(currencyCode) } ?: it.toPlainString()
            },
        source =
            source?.let {
                DividendSourceResponse(
                    yearEndDate = it.yearEndDate,
                    agmDate = it.agmDate,
                    currencyCode = it.currencyCode,
                    amount = it.amount.inCurrency(it.currencyCode),
                    residue =
                        declaration.totalDeclared?.let { total ->
                            (it.amount - total).inCurrency(it.currencyCode)
                        },
                )
            },
        capitalEvidenceAttached = declaration.decision.capitalEvidenceDocumentId != null,
        decision = declaration.decision.toResponse(),
        createdBy = declaration.createdBy,
        createdAt = declaration.createdAt.atOffset(ZoneOffset.UTC),
        rowVersion = declaration.rowVersion,
    )

private fun DividendDecision.toResponse() =
    DividendDecisionResponse(
        regulatorApprovalReference = regulatorApprovalReference,
        submittedBy = submittedBy,
        submittedAt = submittedAt?.atOffset(ZoneOffset.UTC),
        returnReason = returnReason,
        approvedBy = approvedBy,
        approvedAt = approvedAt?.atOffset(ZoneOffset.UTC),
        selfApproved = selfApproved,
        withholdingTaxPercent = terms?.taxPercent?.stripTrailingZeros()?.toPlainString(),
        deductsShareArrears = terms?.deductsShareArrears,
        reversedBy = reversedBy,
        reversedAt = reversedAt?.atOffset(ZoneOffset.UTC),
        reversalReason = reversalReason,
    )

internal fun DividendAllocation.toResponse() =
    DividendAllocationResponse(
        id = id,
        shareAccountId = shareAccountId,
        accountNumber = accountNumber,
        memberId = memberId,
        shareProductCode = productCode,
        currencyCode = currencyCode,
        basisAmount = basisAmount.stripTrailingZeros().toPlainString(),
        gross = gross.inCurrency(currencyCode),
        status = status,
        withholdingTax = split?.withholdingTax?.inCurrency(currencyCode),
        arrearsToShares = split?.arrearsToShares?.inCurrency(currencyCode),
        net = split?.net?.inCurrency(currencyCode),
        journalEntryId = journalEntryId,
        taxJournalEntryId = taxJournalEntryId,
        payoutRoute = payoutRoute,
    )
