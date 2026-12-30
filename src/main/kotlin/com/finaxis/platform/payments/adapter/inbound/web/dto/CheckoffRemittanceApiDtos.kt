package com.finaxis.platform.payments.adapter.inbound.web.dto

import com.finaxis.platform.payments.application.checkoff.CheckoffRemittance
import com.finaxis.platform.payments.application.checkoff.CheckoffRemittanceLine
import com.finaxis.platform.payments.application.checkoff.CheckoffRemittanceTotals
import com.finaxis.platform.payments.application.checkoff.CheckoffRemittanceView
import com.finaxis.platform.payments.application.checkoff.SubmitRemittance
import com.finaxis.platform.payments.application.checkoff.UnpaidLine
import com.finaxis.platform.payments.domain.CheckoffRemittanceReader
import com.finaxis.platform.payments.domain.CheckoffRemittanceStatus
import com.finaxis.platform.payments.domain.CheckoffVariance
import com.finaxis.platform.payments.domain.StatementLines
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Somebody the employer's payment does not cover, in full or in part. */
data class UnpaidLineRequest(
    @field:Schema(description = "A line of the remittance; or `payroll_number`, not both.")
    val lineId: UUID? = null,
    @field:Size(min = 1, max = CheckoffRemittanceReader.MAX_PAYROLL_NUMBER)
    @field:Schema(description = "What the employer calls the person; or `line_id`, not both.")
    val payrollNumber: String? = null,
    @field:Pattern(regexp = PAYMENT_AMOUNT_PATTERN)
    @field:Schema(example = "500.00", description = "All of the line's amount if omitted.")
    val amount: String? = null,
) {
    override fun toString(): String = "UnpaidLineRequest(lineId=$lineId)"
}

/** The employer's payment, and who it leaves unpaid. */
data class SubmitRemittanceRequest(
    @field:NotNull
    @field:Schema(description = "A receipt of the cycle's employer that is SPLIT.")
    val receiptId: UUID?,
    @field:Size(max = StatementLines.MAX_LINES)
    @field:Schema(description = "Who stays unpaid; omit it when the payment covers the file.")
    val unpaid: List<@Valid UnpaidLineRequest>?,
    @field:Schema(
        description =
            "Everybody of these differences stays unpaid in full, except whom `unpaid` names " +
                "with an amount of their own.",
    )
    val unpaidVariances: Set<CheckoffVariance>? = null,
)

/** Why who stays unpaid is refused. */
data class RemittanceReasonRequest(
    @field:Schema(description = "1 to 500 characters.")
    val reason: String?,
)

/** What an employer says it deducted; the amounts are decimal strings of [currencyCode]. */
data class CheckoffRemittanceResponse(
    val id: UUID,
    val checkoffCycleId: UUID,
    val fileProfileId: UUID,
    val status: CheckoffRemittanceStatus,
    val currencyCode: String,
    @field:Schema(description = "What is wrong with a REFUSED file, by line.")
    val findings: List<StatementFindingResponse>,
    @field:Schema(description = "The people the file names; null until it was read.")
    val lineCount: Int?,
    @field:Schema(example = "125000.00")
    val fileAmount: String?,
    @field:Schema(description = "The employer's payment, once it was named.")
    val receiptId: UUID?,
    val unpaidCount: Int?,
    @field:Schema(example = "0.00")
    val unpaidAmount: String?,
    val proposedBy: UUID?,
    val proposedAt: OffsetDateTime?,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    @field:Schema(description = "Null in the answer of a change; the reads show it.")
    val decisionReason: String?,
    val selfApproved: Boolean,
    val creditedAt: OffsetDateTime?,
    val uploadedBy: UUID?,
    val uploadedAt: OffsetDateTime,
    val rowVersion: Long,
)

/** What the employer deducted from one person, and how it differs from what was asked. */
data class CheckoffRemittanceLineResponse(
    val id: UUID,
    @field:Schema(description = "The person's first line in the file; null if it omits them.")
    val lineNumber: Int?,
    val memberId: UUID?,
    @field:Schema(description = "What the file calls somebody nobody knows (UNKNOWN).")
    val payrollNumber: String?,
    @field:Schema(example = "2500.00")
    val amount: String,
    @field:Schema(description = "What was asked for and not credited by an earlier file.")
    val expectedAmount: String,
    val unpaidAmount: String,
    val variance: CheckoffVariance,
    @field:Schema(description = "The receipt that credited them.")
    val receiptId: UUID?,
)

/** What the people of one difference from the schedule come to. */
data class RemittanceVarianceTotalResponse(
    val variance: CheckoffVariance,
    val people: Int,
    @field:Schema(example = "12500.00")
    val expectedAmount: String,
    val amount: String,
    val unpaidAmount: String,
)

/** What a remittance comes to; the amounts are decimal strings of [currencyCode]. */
data class CheckoffRemittanceSummaryResponse(
    val currencyCode: String,
    @field:Schema(description = "One for each difference somebody has; empty until it was read.")
    val totals: List<RemittanceVarianceTotalResponse>,
    @field:Schema(description = "The people the payment covers, in full or in part.")
    val toCreditCount: Int,
    @field:Schema(description = "Those of them who have their receipt.")
    val creditedCount: Int,
)

/** The command of the request. */
internal fun SubmitRemittanceRequest.toCommand() =
    SubmitRemittance(
        receiptId = checkNotNull(receiptId),
        unpaid =
            unpaid.orEmpty().map { entry ->
                UnpaidLine(entry.lineId, entry.payrollNumber, entry.amount?.let(::BigDecimal))
            },
        unpaidVariances = unpaidVariances.orEmpty(),
    )

/** The remittance as the API shows it. */
internal fun CheckoffRemittanceView.toResponse() = remittance.toResponse(currencyCode)

private fun CheckoffRemittance.toResponse(currencyCode: String) =
    CheckoffRemittanceResponse(
        id = id,
        checkoffCycleId = cycleId,
        fileProfileId = fileProfileId,
        status = status,
        currencyCode = currencyCode,
        findings = findings.map { it.toResponse() },
        lineCount = total?.lineCount,
        fileAmount = total?.amount?.inCurrency(currencyCode),
        receiptId = payment?.receiptId,
        unpaidCount = payment?.unpaidCount,
        unpaidAmount = payment?.unpaidAmount?.inCurrency(currencyCode),
        proposedBy = proposal?.by,
        proposedAt = proposal?.at?.atOffset(ZoneOffset.UTC),
        decidedBy = decision?.by,
        decidedAt = decision?.at?.atOffset(ZoneOffset.UTC),
        decisionReason = decisionReason,
        selfApproved = selfApproved,
        creditedAt = creditedAt?.atOffset(ZoneOffset.UTC),
        uploadedBy = uploadedBy,
        uploadedAt = uploadedAt.atOffset(ZoneOffset.UTC),
        rowVersion = rowVersion,
    )

/** The line, its amounts in [currencyCode]. */
internal fun CheckoffRemittanceLine.toResponse(currencyCode: String) =
    CheckoffRemittanceLineResponse(
        id = id,
        lineNumber = lineNumber,
        memberId = memberId,
        payrollNumber = payrollNumber,
        amount = amount.inCurrency(currencyCode),
        expectedAmount = expected.inCurrency(currencyCode),
        unpaidAmount = unpaid.inCurrency(currencyCode),
        variance = variance,
        receiptId = receiptId,
    )

/** The summary as the API shows it. */
internal fun CheckoffRemittanceTotals.toResponse() =
    CheckoffRemittanceSummaryResponse(
        currencyCode = currencyCode,
        totals =
            summary.totals.map {
                RemittanceVarianceTotalResponse(
                    variance = it.variance,
                    people = it.people,
                    expectedAmount = it.expected.inCurrency(currencyCode),
                    amount = it.amount.inCurrency(currencyCode),
                    unpaidAmount = it.unpaid.inCurrency(currencyCode),
                )
            },
        toCreditCount = summary.toCredit,
        creditedCount = summary.credited,
    )
