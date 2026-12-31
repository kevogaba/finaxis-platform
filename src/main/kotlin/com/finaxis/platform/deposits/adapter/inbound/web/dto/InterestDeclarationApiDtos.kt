package com.finaxis.platform.deposits.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.deposits.application.declaration.DeclarationOutcome
import com.finaxis.platform.deposits.application.declaration.DeclareInterimCommand
import com.finaxis.platform.deposits.application.declaration.DeclareYearCommand
import com.finaxis.platform.deposits.application.declaration.DeclaredTerms
import com.finaxis.platform.deposits.application.declaration.InterestAllocation
import com.finaxis.platform.deposits.application.declaration.InterestDeclaration
import com.finaxis.platform.deposits.domain.DeclarationKind
import com.finaxis.platform.deposits.domain.DeclarationStatus
import com.finaxis.platform.deposits.domain.InterestRoute
import com.finaxis.platform.deposits.domain.InterestSource
import com.finaxis.platform.deposits.domain.YearlyBasis
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** The rate of one fiscal year for one product. */
data class DeclareYearInterestRequest(
    @field:NotNull
    @field:Schema(description = "A BOSA deposit product with approved terms in force.")
    val bosaProductId: UUID?,
    @field:NotNull
    @field:Schema(description = "A fiscal year that has ended.")
    val fiscalYearId: UUID?,
    @field:NotNull
    @field:Pattern(regexp = PERCENT_PATTERN)
    @field:Schema(example = "7.5", description = "A yearly percentage, 0 to 100.")
    val ratePercent: String?,
    @field:Schema(
        description =
            "The POSTED surplus appropriation the interest draws on; named exactly when the " +
                "by-laws pay it out of the surplus.",
    )
    val appropriationId: UUID?,
) {
    /** The command this request states. */
    fun toCommand() =
        DeclareYearCommand(
            productId = checkNotNull(bosaProductId),
            ratePercent = checkNotNull(ratePercent).toBigDecimal(),
            fiscalYearId = checkNotNull(fiscalYearId),
            appropriationId = appropriationId,
        )
}

/** The rate for members who leave before their year's rate is declared. */
data class DeclareInterimInterestRequest(
    @field:NotNull
    @field:Schema(description = "A BOSA deposit product with approved terms in force.")
    val bosaProductId: UUID?,
    @field:NotNull
    @field:Pattern(regexp = PERCENT_PATTERN)
    @field:Schema(example = "4", description = "A yearly percentage, 0 to 100.")
    val ratePercent: String?,
    @field:NotNull
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(
        type = "string",
        example = "01-02-2027",
        description = "From the business date to one year after it.",
    )
    val effectiveFrom: LocalDate?,
) {
    /** The command this request states. */
    fun toCommand() =
        DeclareInterimCommand(
            productId = checkNotNull(bosaProductId),
            ratePercent = checkNotNull(ratePercent).toBigDecimal(),
            effectiveFrom = checkNotNull(effectiveFrom),
        )
}

/** Why a declaration is rejected or reversed. */
data class InterestReasonRequest(
    @field:Schema(description = "1 to 500 characters.")
    val reason: String?,
)

/** What an act left a declaration as; it repeats no typed text. */
data class InterestDeclarationStateResponse(
    val id: UUID,
    val status: DeclarationStatus,
)

/** The interest declared on one product, for a year or for members who leave. */
data class InterestDeclarationResponse(
    val id: UUID,
    val bosaProductId: UUID,
    val productCode: String,
    val kind: DeclarationKind,
    val status: DeclarationStatus,
    @field:Schema(example = "7.5")
    val ratePercent: String,
    @field:Schema(description = "Of a YEAR declaration.")
    val fiscalYearId: UUID?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(type = "string", example = "01-01-2026")
    val yearStartDate: LocalDate?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(type = "string", example = "31-12-2026")
    val yearEndDate: LocalDate?,
    val basis: YearlyBasis?,
    @field:Schema(description = "EXPENSE of the year, or out of the SURPLUS.")
    val interestSource: InterestSource?,
    val appropriationId: UUID?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(
        type = "string",
        example = "01-02-2027",
        description = "Of an INTERIM declaration.",
    )
    val effectiveFrom: LocalDate?,
    val currencyCode: String,
    @field:Schema(
        example = "120000.00",
        description = "What all accounts get before tax; absent until it is worked out.",
    )
    val totalGross: String?,
    val meetingMinuteAttached: Boolean,
    @field:Schema(example = "15", description = "Fixed by the first payment.")
    val withholdingTaxPercent: String?,
    val declaredBy: UUID,
    val declaredAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
    val selfApproved: Boolean?,
    val reversedBy: UUID?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(type = "string", example = "15-03-2027")
    val reversedOn: LocalDate?,
    val reversalReason: String?,
) {
    override fun toString(): String = "InterestDeclarationResponse(id=$id)"
}

/** What a declaration came to. */
data class InterestTotalsResponse(
    val id: UUID,
    val status: DeclarationStatus,
    val currencyCode: String,
    val accounts: Int,
    @field:Schema(example = "120000.00")
    val grossAmount: String,
    @field:Schema(example = "18000.00", description = "What was withheld so far.")
    val withholdingTaxAmount: String,
    @field:Schema(example = "102000.00", description = "What members got so far, after tax.")
    val paidAmount: String,
    @field:Schema(
        example = "0.00",
        description = "What is posted and still owed: before tax for a share never taxed.",
    )
    val owedAmount: String,
    @field:Schema(
        nullable = true,
        example = "15",
        description =
            "The rate the first payment fixed, or the one in force today. Null when the " +
                "regulatory pack states none: nobody can be paid then.",
    )
    val taxPercent: String?,
    @field:Schema(
        nullable = true,
        example = "18000.00",
        description = "The tax on all of it at that rate, paid or not.",
    )
    val expectedTaxAmount: String?,
    @field:Schema(
        nullable = true,
        example = "102000.00",
        description = "What the members get of all of it, after tax.",
    )
    val expectedNetAmount: String?,
) {
    override fun toString(): String = "InterestTotalsResponse(id=$id)"
}

/** What one account gets. */
data class InterestAllocationResponse(
    val id: UUID,
    val bosaAccountId: UUID,
    val accountNumber: String,
    val memberId: UUID,
    val branchId: UUID,
    @field:Schema(
        example = "50000.00",
        description = "The balance, or the average of the month ends, it is worked out on.",
    )
    val basisAmount: String,
    @field:Schema(example = "3750.00")
    val grossAmount: String,
    @field:Schema(example = "562.50", description = "Absent until a payment withheld it.")
    val withholdingTaxAmount: String?,
    @field:Schema(example = "3187.50")
    val netAmount: String?,
    val currencyCode: String,
    val postingJournalId: UUID?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(type = "string", example = "31-03-2027")
    val paidOn: LocalDate?,
    val paidRoute: InterestRoute?,
    val paymentJournalId: UUID?,
) {
    override fun toString(): String = "InterestAllocationResponse(id=$id)"
}

/** The response of an act. */
internal fun InterestDeclaration.toStateResponse() = InterestDeclarationStateResponse(id, status)

/** The response of one declaration. */
internal fun InterestDeclaration.toResponse(): InterestDeclarationResponse {
    val year = terms as? DeclaredTerms.Year
    return InterestDeclarationResponse(
        id = id,
        bosaProductId = product.id,
        productCode = product.code,
        kind = terms.kind,
        status = status,
        ratePercent = terms.ratePercent.asPercent(),
        fiscalYearId = year?.fiscalYearId,
        yearStartDate = year?.startDate,
        yearEndDate = year?.endDate,
        basis = year?.basis,
        interestSource = year?.source,
        appropriationId = year?.appropriationId,
        effectiveFrom = (terms as? DeclaredTerms.Interim)?.effectiveFrom,
        currencyCode = product.currencyCode,
        totalGross = totalGross?.inCurrency(product.currencyCode),
        meetingMinuteAttached = meetingDocumentId != null,
        withholdingTaxPercent = tax?.percent?.asPercent(),
        declaredBy = declaredBy,
        declaredAt = declaredAt.atOffset(ZoneOffset.UTC),
        decidedBy = decision?.by,
        decidedAt = decision?.at?.atOffset(ZoneOffset.UTC),
        decisionReason = decision?.reason,
        selfApproved = decision?.selfApproved,
        reversedBy = reversal?.by,
        reversedOn = reversal?.on,
        reversalReason = reversal?.reason,
    )
}

/** The response of what [declaration] came to. */
internal fun DeclarationOutcome.toResponse(
    declaration: InterestDeclaration,
): InterestTotalsResponse {
    val currency = declaration.product.currencyCode
    return InterestTotalsResponse(
        id = declaration.id,
        status = declaration.status,
        currencyCode = currency,
        accounts = totals.accounts,
        grossAmount = totals.gross.inCurrency(currency),
        withholdingTaxAmount = totals.withholdingTax.inCurrency(currency),
        paidAmount = totals.paid.inCurrency(currency),
        owedAmount = totals.owed.inCurrency(currency),
        taxPercent = taxPercent?.asPercent(),
        expectedTaxAmount = expectedTax?.inCurrency(currency),
        expectedNetAmount = expectedNet?.inCurrency(currency),
    )
}

/** The response of one account's share. */
internal fun InterestAllocation.toResponse(currencyCode: String) =
    InterestAllocationResponse(
        id = id,
        bosaAccountId = depositAccountId,
        accountNumber = accountNumber,
        memberId = memberId,
        branchId = branchId,
        basisAmount = basisAmount.inCurrency(currencyCode),
        grossAmount = gross.inCurrency(currencyCode),
        withholdingTaxAmount = split?.withholdingTax?.inCurrency(currencyCode),
        netAmount = split?.net?.inCurrency(currencyCode),
        currencyCode = currencyCode,
        postingJournalId = postingJournalId,
        paidOn = paidOn,
        paidRoute = paidRoute,
        paymentJournalId = paymentJournalId,
    )
