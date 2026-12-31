package com.finaxis.platform.lending.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.lending.application.product.LoanQuoteResult
import com.finaxis.platform.lending.domain.ChargeRole
import com.finaxis.platform.lending.domain.ChargeTiming
import com.finaxis.platform.lending.domain.LoanQuote
import com.finaxis.platform.lending.domain.QuotedCharge
import com.finaxis.platform.lending.domain.ScheduleLine
import io.swagger.v3.oas.annotations.media.Schema
import java.time.LocalDate

/** What a loan would be, when every instalment is paid on its day. */
data class LoanQuoteResponse(
    val currencyCode: String,
    @field:Schema(description = "What was asked for.")
    val amount: String,
    @field:Schema(description = "Held back from what the member gets.")
    val deductedCharges: String,
    @field:Schema(description = "Added to the principal.")
    val capitalisedCharges: String,
    @field:Schema(description = "What the member gets.")
    val netPayout: String,
    @field:Schema(description = "What the member owes from the first day.")
    val principal: String,
    val totalInterest: String,
    @field:Schema(description = "The charges paid with the instalments.")
    val totalInstalmentCharges: String,
    @field:Schema(description = "Everything the member pays after the payout.")
    val totalPayable: String,
    @field:Schema(
        description = "What the loan costs a year with interest and charges, in percent.",
        example = "15.39",
    )
    val effectiveAnnualRate: String,
    val charges: List<QuotedChargeResponse>,
    val schedule: List<ScheduleLineResponse>,
)

/** What one charge comes to each time it is taken. */
data class QuotedChargeResponse(
    val code: String,
    val name: String,
    val timing: ChargeTiming,
    val role: ChargeRole,
    val amount: String,
)

/** One instalment. */
data class ScheduleLineResponse(
    val instalmentNumber: Int,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val dueOn: LocalDate,
    val principalDue: String,
    val interestDue: String,
    val chargesDue: String,
    val totalDue: String,
    @field:Schema(description = "The principal still owed once this is paid.")
    val principalAfter: String,
)

internal fun LoanQuoteResult.toResponse() =
    LoanQuoteResponse(
        currencyCode = currencyCode,
        amount = quote.request.amount.inCurrency(currencyCode),
        deductedCharges = quote.deducted.inCurrency(currencyCode),
        capitalisedCharges = quote.capitalised.inCurrency(currencyCode),
        netPayout = quote.received.inCurrency(currencyCode),
        principal = quote.principal.inCurrency(currencyCode),
        totalInterest = quote.totalInterest.inCurrency(currencyCode),
        totalInstalmentCharges = quote.totalFees.inCurrency(currencyCode),
        totalPayable = quote.totalPayable.inCurrency(currencyCode),
        effectiveAnnualRate = quote.effectiveRatePercent.toPlainString(),
        charges = quote.charges.map { it.toResponse(currencyCode) },
        schedule = quote.lines.map { it.toResponse(quote, currencyCode) },
    )

internal fun QuotedCharge.toResponse(currencyCode: String) =
    QuotedChargeResponse(
        code = charge.code,
        name = charge.name,
        timing = charge.timing,
        role = charge.role,
        amount = amount.inCurrency(currencyCode),
    )

private fun ScheduleLine.toResponse(
    quote: LoanQuote,
    currencyCode: String,
) = ScheduleLineResponse(
    instalmentNumber = number,
    dueOn = period.dueOn,
    principalDue = principalDue.inCurrency(currencyCode),
    interestDue = interestDue.inCurrency(currencyCode),
    chargesDue = quote.feesOf(this).inCurrency(currencyCode),
    totalDue = quote.totalOf(this).inCurrency(currencyCode),
    principalAfter = principalAfter.inCurrency(currencyCode),
)
