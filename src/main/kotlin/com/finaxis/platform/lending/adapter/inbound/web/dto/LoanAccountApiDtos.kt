package com.finaxis.platform.lending.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.common.payments.DeductionVariance
import com.finaxis.platform.common.payments.DeductionVarianceKind
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanInstalment
import com.finaxis.platform.lending.application.accounts.LoanMovement
import com.finaxis.platform.lending.application.query.LoanOverview
import com.finaxis.platform.lending.domain.LoanMovementType
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.LoanStatus
import com.finaxis.platform.lending.domain.RepaymentSource
import io.swagger.v3.oas.annotations.media.Schema
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.Currency
import java.util.UUID

/** Parts of a debt, as decimal strings. */
data class LoanPartsResponse(
    val principal: String,
    @field:Schema(description = "To six decimals, because interest is earned by the day.")
    val interest: String,
    val fees: String,
    val penalty: String,
    val total: String,
)

/** A loan with what is owed on it. */
data class LoanAccountResponse(
    val id: UUID,
    val loanNumber: String,
    val memberId: UUID,
    val branchId: UUID,
    @field:Schema(description = "Null for a loan the society brought in when it opened.")
    val loanApplicationId: UUID?,
    val loanProductId: UUID,
    val loanProductName: String,
    val loanProductVersionId: UUID,
    val currencyCode: String,
    val annualRatePercent: String,
    val approvedPrincipal: String,
    val instalments: Int,
    @field:Schema(description = "The schedule that runs; a restructure starts another.")
    val scheduleVersion: Int,
    @field:Schema(description = "The loan that this one cleared.")
    val replacesLoanId: UUID?,
    val status: LoanStatus,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val disbursedOn: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val maturesOn: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val closedOn: LocalDate?,
    @field:Schema(description = "Everything owed, due or not. Interest is what was earned so far.")
    val owed: LoanPartsResponse,
    @field:Schema(description = "Of it, the principal that is due by now.")
    val principalDue: String,
    @field:Schema(description = "Of it, the interest that is due by now.")
    val interestDue: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(description = "The due date of the oldest instalment that is not paid.")
    val pastDueSince: LocalDate?,
    val daysPastDue: Int,
    @field:Schema(description = "How far its payments are; null for a loan that does not run.")
    val payments: LoanPaymentsResponse?,
    val rowVersion: Long,
)

/** One instalment of the running schedule. */
data class LoanInstalmentResponse(
    val number: Int,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val periodFrom: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val dueOn: LocalDate,
    val principalDue: String,
    val interestDue: String,
    @field:Schema(description = "The charges that fall due with it.")
    val feesDue: String,
    val totalDue: String,
)

/** One month in which an employer did not pay what it was asked to for the loan's member. */
data class LoanDeductionResponse(
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(description = "The first day of the month")
    val period: LocalDate,
    val employerId: UUID,
    val kind: DeductionVarianceKind,
    @field:Schema(description = "What the employer was asked to deduct for the member in all")
    val expected: String,
    @field:Schema(description = "What was credited to the member")
    val credited: String,
    val currencyCode: String,
)

/** Maps a difference to its response. */
internal fun DeductionVariance.toResponse() =
    LoanDeductionResponse(
        period = period,
        employerId = employerId,
        kind = kind,
        expected = expected.inCurrency(currencyCode),
        credited = credited.inCurrency(currencyCode),
        currencyCode = currencyCode,
    )

/** One thing that happened to a loan. */
data class LoanMovementResponse(
    val id: UUID,
    val movementType: LoanMovementType,
    @field:Schema(description = "What it did to each part of the debt; negative when it took off.")
    val parts: LoanPartsResponse,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val valueDate: LocalDate,
    @field:Schema(description = "Where a repayment came from; null for anything else.")
    val paidFrom: RepaymentSource?,
    val journalEntryId: UUID,
    @field:Schema(description = "The movement that this one undid.")
    val reversesMovementId: UUID?,
    @field:Schema(description = "What rounding took from or gave to the interest beside `parts`.")
    val interestAdjustment: String?,
    val recordedAt: OffsetDateTime,
    val recordedBy: UUID?,
)

internal fun LoanOverview.toResponse() =
    with(loan) {
        LoanAccountResponse(
            id = id,
            loanNumber = loanNumber,
            memberId = memberId,
            branchId = branchId,
            loanApplicationId = applicationId,
            loanProductId = product.productId,
            loanProductName = product.name,
            loanProductVersionId = productVersionId,
            currencyCode = currencyCode,
            annualRatePercent = terms.annualRate.stripTrailingZeros().toPlainString(),
            approvedPrincipal = terms.approvedPrincipal.inCurrency(currencyCode),
            instalments = terms.instalments,
            scheduleVersion = scheduleVersion,
            replacesLoanId = terms.replacesLoanId,
            status = status,
            disbursedOn = terms.disbursedOn,
            maturesOn = terms.maturesOn,
            closedOn = closedOn,
            owed = position.owed.toResponse(currencyCode),
            principalDue = position.principalDue.inCurrency(currencyCode),
            interestDue = position.interestDue.inCurrency(currencyCode),
            pastDueSince = position.pastDueSince,
            daysPastDue = position.daysPastDue,
            payments = payments?.toResponse(currencyCode),
            rowVersion = rowVersion,
        )
    }

internal fun LoanInstalment.toResponse(currencyCode: String) =
    LoanInstalmentResponse(
        number = number,
        periodFrom = periodFrom,
        dueOn = dueOn,
        principalDue = principalDue.inCurrency(currencyCode),
        interestDue = interestDue.inCurrency(currencyCode),
        feesDue = feesDue.inCurrency(currencyCode),
        totalDue = (principalDue + interestDue + feesDue).inCurrency(currencyCode),
    )

internal fun LoanMovement.toResponse(currencyCode: String) =
    LoanMovementResponse(
        id = id,
        movementType = type,
        parts = parts.toResponse(currencyCode),
        valueDate = valueDate,
        paidFrom = paidFrom,
        journalEntryId = journalEntryId,
        reversesMovementId = reversesMovementId,
        interestAdjustment = interestAdjustment?.exactIn(currencyCode),
        recordedAt = recordedAt.atUtc(),
        recordedBy = recordedBy,
    )

internal fun LoanParts.toResponse(currencyCode: String) =
    LoanPartsResponse(
        principal = principal.inCurrency(currencyCode),
        interest = interest.exactIn(currencyCode),
        fees = fees.inCurrency(currencyCode),
        penalty = penalty.inCurrency(currencyCode),
        total = total.exactIn(currencyCode),
    )

/** The amount with every decimal it has, and at least those of the currency. */
private fun BigDecimal.exactIn(currencyCode: String): String {
    val exact = stripTrailingZeros()
    val digits = Currency.getInstance(currencyCode).defaultFractionDigits
    return exact.setScale(maxOf(exact.scale(), digits)).toPlainString()
}
