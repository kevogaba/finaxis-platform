package com.finaxis.platform.lending.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.lending.application.applications.MadeOffer
import com.finaxis.platform.lending.domain.LoanComponent
import com.finaxis.platform.lending.domain.LoanOffer
import com.finaxis.platform.lending.domain.PrepaymentMode
import com.finaxis.platform.lending.domain.RepaymentFrequency
import io.swagger.v3.oas.annotations.media.Schema
import java.time.LocalDate

/** The offer as it was made. */
data class LoanOfferResponse(
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val offeredOn: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(
        description = "The last day on which it can be accepted.",
        example = DATE_EXAMPLE,
        type = "string",
    )
    val expiresOn: LocalDate,
    @field:Schema(description = "The SHA-256 digest of the offer as it is stored.")
    val digest: String,
    val currencyCode: String,
    @field:Schema(description = "What was approved, before any charge.")
    val approvedAmount: String,
    val deductedCharges: String,
    val capitalisedCharges: String,
    @field:Schema(description = "What the member gets.")
    val netPayout: String,
    @field:Schema(description = "What the member owes from the first day.")
    val principal: String,
    val totalInterest: String,
    val totalPayable: String,
    @field:Schema(description = "Percent a year with interest and charges.", example = "15.39")
    val effectiveAnnualRate: String,
    val interest: LoanInterestDto,
    val frequency: RepaymentFrequency,
    val allocationOrder: List<LoanComponent>,
    val prepaymentMode: PrepaymentMode,
    val security: List<LoanSecurityDto>,
    val penalty: LoanPenaltyDto?,
    @field:Schema(description = "What clearing the loan early costs.")
    val payoffCharges: List<LoanChargeDto>,
    val charges: List<QuotedChargeResponse>,
    @field:Schema(description = "As if the loan were paid out on the day of the offer.")
    val schedule: List<ScheduleLineResponse>,
)

internal fun LoanOffer.toResponse(made: MadeOffer) =
    LoanOfferResponse(
        offeredOn = offeredOn,
        expiresOn = made.expiresOn,
        digest = made.digest,
        currencyCode = currencyCode,
        approvedAmount = amounts.approved.inCurrency(currencyCode),
        deductedCharges = amounts.deducted.inCurrency(currencyCode),
        capitalisedCharges = amounts.capitalised.inCurrency(currencyCode),
        netPayout = amounts.netPayout.inCurrency(currencyCode),
        principal = amounts.principal.inCurrency(currencyCode),
        totalInterest = amounts.totalInterest.inCurrency(currencyCode),
        totalPayable = amounts.totalPayable.inCurrency(currencyCode),
        effectiveAnnualRate = amounts.effectiveRatePercent.toPlainString(),
        interest = terms.interest.toText(),
        frequency = terms.frequency,
        allocationOrder = terms.allocationOrder,
        prepaymentMode = terms.prepaymentMode,
        security = terms.security.map { LoanSecurityDto(it.kind, it.coverPercent.asNumber()) },
        penalty = terms.penalty?.toText(currencyCode),
        payoffCharges = terms.payoffCharges.map { it.toText(currencyCode) },
        charges =
            charges.map {
                QuotedChargeResponse(
                    code = it.code,
                    name = it.name,
                    timing = it.timing,
                    role = it.role,
                    amount = it.amount.inCurrency(currencyCode),
                )
            },
        schedule =
            schedule.map {
                ScheduleLineResponse(
                    instalmentNumber = it.number,
                    dueOn = it.dueOn,
                    principalDue = it.principal.inCurrency(currencyCode),
                    interestDue = it.interest.inCurrency(currencyCode),
                    chargesDue = it.charges.inCurrency(currencyCode),
                    totalDue = it.total.inCurrency(currencyCode),
                    principalAfter = it.principalAfter.inCurrency(currencyCode),
                )
            },
    )
