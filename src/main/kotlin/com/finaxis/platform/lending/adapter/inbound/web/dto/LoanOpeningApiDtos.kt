package com.finaxis.platform.lending.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.lending.application.opening.LoanImportReport
import com.finaxis.platform.lending.application.opening.LoanOpeningTotal
import com.finaxis.platform.lending.application.opening.OldLoan
import com.finaxis.platform.lending.application.opening.OverduePart
import com.finaxis.platform.lending.application.opening.RemainingInstalments
import com.finaxis.platform.lending.application.opening.StatedLoanOpening
import com.finaxis.platform.lending.domain.LoanParts
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** Some of the loans that ran in the old books. */
data class StateLoanOpeningLinesRequest(
    @field:NotNull
    @field:Size(min = 1, max = 500)
    val lines: List<@Valid LoanOpeningLineRequest>?,
) {
    override fun toString(): String = "StateLoanOpeningLinesRequest"
}

/** One loan on the opening date. */
data class LoanOpeningLineRequest(
    @field:NotNull
    val memberId: UUID?,
    @field:NotNull
    val loanProductId: UUID?,
    @field:NotNull
    @field:Pattern(regexp = OLD_NUMBER_PATTERN)
    @field:Schema(
        example = "LN-000417",
        description =
            "The loan's number in the old books, which it keeps. It names the line; stating it " +
                "again replaces the line.",
    )
    val oldLoanNumber: String?,
    @field:NotNull
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(type = "string", example = "14-02-2026")
    val paidOutOn: LocalDate?,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "120000.00", description = "What was lent.")
    val originalPrincipal: String?,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(
        example = "80000.00",
        description = "What is still owed of it, overdue or not. Zero takes the loan out.",
    )
    val principal: String?,
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(
        example = "1200.00",
        description =
            "The interest earned up to and with the opening date and not paid, overdue or not.",
    )
    val accruedInterest: String? = null,
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "0.00", description = "The charges that are due and not paid.")
    val fees: String? = null,
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "0.00")
    val penalties: String? = null,
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "10000.00", description = "The part of `principal` that is late.")
    val principalOverdue: String? = null,
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "800.00", description = "The part of `accrued_interest` that is late.")
    val interestOverdue: String? = null,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(
        type = "string",
        example = "31-10-2026",
        description =
            "When the oldest instalment that is not fully paid was due; exactly when something " +
                "is overdue. All that is overdue counts from it.",
    )
    val overdueSince: LocalDate? = null,
    @field:NotNull
    @field:Pattern(regexp = RATE_PATTERN)
    @field:Schema(example = "12", description = "In percent a year; the loan keeps it.")
    val annualRate: String?,
    @field:NotNull
    @field:Min(0)
    @field:Max(MOST_INSTALMENTS)
    @field:Schema(description = "How many instalments are not due yet.")
    val instalmentsLeft: Int?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(
        type = "string",
        example = "31-01-2027",
        description = "When the first of them is due; after the opening date.",
    )
    val nextDueOn: LocalDate? = null,
    @field:Min(0)
    @field:Max(MOST_RESTRUCTURES)
    @field:Schema(description = "How often the loan was restructured; 0 if left out.")
    val timesRestructured: Int? = null,
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(
        example = "0.00",
        description = "What of the member's own deposits is pledged for the loan.",
    )
    val pledgedAmount: String? = null,
) {
    override fun toString(): String = "LoanOpeningLineRequest"

    private companion object {
        const val OLD_NUMBER_PATTERN = "^[A-Za-z0-9][A-Za-z0-9 ./_-]{0,59}$"
        const val RATE_PATTERN = "^\\d{1,3}(\\.\\d{1,6})?$"
        const val MOST_INSTALMENTS = 600L
        const val MOST_RESTRUCTURES = 99L
    }
}

/** The line as the service takes it. */
internal fun LoanOpeningLineRequest.toOldLoan() =
    OldLoan(
        memberId = checkNotNull(memberId),
        loanProductId = checkNotNull(loanProductId),
        number = checkNotNull(oldLoanNumber),
        disbursedOn = checkNotNull(paidOutOn),
        originalPrincipal = originalPrincipal.orZero(),
        owed =
            LoanParts(
                principal = principal.orZero(),
                interest = accruedInterest.orZero(),
                fees = fees.orZero(),
                penalty = penalties.orZero(),
            ),
        overdue =
            OverduePart(
                principal = principalOverdue.orZero(),
                interest = interestOverdue.orZero(),
                since = overdueSince,
            ),
        annualRate = annualRate.orZero(),
        remaining = RemainingInstalments(checkNotNull(instalmentsLeft), nextDueOn),
        timesRestructured = timesRestructured ?: 0,
        pledged = pledgedAmount.orZero(),
    )

private fun String?.orZero(): BigDecimal = this?.let(::BigDecimal) ?: BigDecimal.ZERO

/** What the loans of a batch total. */
data class LoanOpeningTotalsResponse(
    val openingBalanceBatchId: UUID,
    @field:Schema(description = "One for each branch.")
    val totals: List<LoanOpeningTotalResponse>,
)

/** What a batch opens in one branch. */
data class LoanOpeningTotalResponse(
    val branchId: UUID,
    val currencyCode: String,
    val loans: Long,
    @field:Schema(
        example = "4500000.00",
        description = "The batch's line on the `LOAN_PRINCIPAL` account must debit this.",
    )
    val principal: String,
    @field:Schema(
        example = "31200.00",
        description =
            "The batch's line on the `ACCRUED_INTEREST_RECEIVABLE` account must debit this.",
    )
    val accruedInterest: String,
    @field:Schema(
        example = "2500.00",
        description =
            "The batch's lines on the accounts for the charges and penalties of the products " +
                "must debit this; it is checked when the batch is approved.",
    )
    val feesAndPenalties: String,
)

/** The totals of the batch [batchId]. */
internal fun List<LoanOpeningTotal>.toResponse(batchId: UUID) =
    LoanOpeningTotalsResponse(batchId, map { it.toResponse() })

/** The response of one total. */
internal fun LoanOpeningTotal.toResponse() =
    LoanOpeningTotalResponse(
        branchId = branchId,
        currencyCode = currencyCode,
        loans = loans,
        principal = principal.inCurrency(currencyCode),
        accruedInterest = accruedInterest.inCurrency(currencyCode),
        feesAndPenalties = fees.inCurrency(currencyCode),
    )

/** One loan of the opening detail. */
data class LoanOpeningLineResponse(
    val memberId: UUID,
    val loanProductId: UUID,
    val productCode: String,
    val branchId: UUID,
    val oldLoanNumber: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val paidOutOn: LocalDate,
    val currencyCode: String,
    val originalPrincipal: String,
    val principal: String,
    val accruedInterest: String,
    val fees: String,
    val penalties: String,
    val principalOverdue: String,
    val interestOverdue: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val overdueSince: LocalDate?,
    @field:Schema(example = "12")
    val annualRate: String,
    val instalmentsLeft: Int,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val nextDueOn: LocalDate?,
    val timesRestructured: Int,
    val pledgedAmount: String,
    @field:Schema(description = "The loan, once the batch was approved.")
    val loanId: UUID?,
) {
    override fun toString(): String = "LoanOpeningLineResponse(loanId=$loanId)"
}

/** The response of one line. */
internal fun StatedLoanOpening.toResponse() =
    LoanOpeningLineResponse(
        memberId = loan.memberId,
        loanProductId = loan.loanProductId,
        productCode = productCode,
        branchId = branchId,
        oldLoanNumber = loan.number,
        paidOutOn = loan.disbursedOn,
        currencyCode = currencyCode,
        originalPrincipal = loan.originalPrincipal.inCurrency(currencyCode),
        principal = loan.owed.principal.inCurrency(currencyCode),
        accruedInterest = loan.owed.interest.inCurrency(currencyCode),
        fees = loan.owed.fees.inCurrency(currencyCode),
        penalties = loan.owed.penalty.inCurrency(currencyCode),
        principalOverdue = loan.overdue.principal.inCurrency(currencyCode),
        interestOverdue = loan.overdue.interest.inCurrency(currencyCode),
        overdueSince = loan.overdue.since,
        annualRate = loan.annualRate.asNumber(),
        instalmentsLeft = loan.remaining.count,
        nextDueOn = loan.remaining.nextDueOn,
        timesRestructured = loan.timesRestructured,
        pledgedAmount = loan.pledged.inCurrency(currencyCode),
        loanId = id.takeIf { opened },
    )

/** A file of old loans. */
data class ImportLoanOpeningsRequest(
    @field:NotNull
    @field:Size(min = 1, max = MAX_CSV_CHARACTERS)
    @field:Schema(
        description = "The file's text. Its first line is exactly the header the route names.",
    )
    val csv: String?,
    @field:NotNull
    @field:Schema(description = "Whether to check the file and load nothing.")
    val checkOnly: Boolean?,
) {
    override fun toString(): String = "ImportLoanOpeningsRequest(checkOnly=$checkOnly)"

    private companion object {
        const val MAX_CSV_CHARACTERS = 500_000
    }
}

/** What a file holds, and whether it was loaded. */
data class LoanImportReportResponse(
    @field:Schema(description = "Whether the file was loaded: not when only checked or at fault.")
    val loaded: Boolean,
    val rowCount: Int,
    @field:Schema(description = "All of them; `problems` lists the first 500 by row.")
    val problemCount: Int,
    val problems: List<LoanImportProblemResponse>,
    @field:Schema(description = "What the rows of this file total; empty when it is at fault.")
    val fileTotals: List<LoanOpeningTotalResponse>,
    @field:Schema(
        description = "What the loans of the batch now total; empty unless the file was loaded.",
    )
    val totals: List<LoanOpeningTotalResponse>,
)

/** A row at fault; the header is row 1. It never carries the cell. */
data class LoanImportProblemResponse(
    val row: Int,
    @field:Schema(example = "member_unknown")
    val code: String,
)

private const val MAX_LISTED_ROWS = 500

/** The response of a report. */
internal fun LoanImportReport.toResponse() =
    LoanImportReportResponse(
        loaded = loaded,
        rowCount = rowCount,
        problemCount = problems.size,
        problems =
            problems.take(MAX_LISTED_ROWS).map { LoanImportProblemResponse(it.row, it.code) },
        fileTotals = fileTotals.map { it.toResponse() },
        totals = totals.map { it.toResponse() },
    )
