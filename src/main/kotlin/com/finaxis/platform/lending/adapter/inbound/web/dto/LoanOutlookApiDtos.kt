package com.finaxis.platform.lending.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.lending.application.accounts.ArrearsBand
import com.finaxis.platform.lending.application.accounts.LoanArrears
import com.finaxis.platform.lending.application.accounts.LoanInstalment
import com.finaxis.platform.lending.application.accounts.LoanPayments
import com.finaxis.platform.lending.application.accounts.principalAndInterest
import com.finaxis.platform.lending.application.query.RepaymentOutlook
import io.swagger.v3.oas.annotations.media.Schema
import java.time.LocalDate
import java.util.UUID

/** How far the payments of a running loan are. */
data class LoanPaymentsResponse(
    @field:Schema(description = "How many instalments of the schedule that runs are paid in full.")
    val instalmentsPaid: Int,
    @field:Schema(description = "How many it has.")
    val instalments: Int,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(description = "When the next one falls due, today or later; null after the last.")
    val nextDueOn: LocalDate?,
    @field:Schema(description = "What is left to pay of it. What is late is not in it.")
    val nextDueAmount: String?,
)

/** The late loans of one band, added up. */
data class LoanArrearsResponse(
    val band: ArrearsBand,
    val fromDays: Int,
    @field:Schema(description = "Null for the band that has no end.")
    val toDays: Int?,
    val currencyCode: String,
    val loans: Long,
    @field:Schema(description = "What is due on them and not paid.")
    val overdue: String,
    @field:Schema(description = "All the principal still owed on them, due or not.")
    val outstandingPrincipal: String,
)

/** The late loans added up by how late they are. */
data class LoanArrearsSummaryResponse(
    @field:Schema(description = "A band without a late loan is left out.")
    val bands: List<LoanArrearsResponse>,
)

/** The instalments of a loan that are still to come. */
data class ComingInstalmentsResponse(
    val instalments: Int,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val nextDueOn: LocalDate?,
    @field:Schema(description = "The principal and interest of the next one.")
    val nextInstalment: String?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val endsOn: LocalDate?,
)

/** What a repayment would do to a loan today. */
data class RepaymentOutlookResponse(
    val loanId: UUID,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val on: LocalDate,
    val currencyCode: String,
    val amount: String,
    @field:Schema(description = "What it pays of each part of the debt.")
    val parts: LoanPartsResponse,
    @field:Schema(description = "What the product charges for clearing the loan early, if it does.")
    val charges: List<QuotedChargeResponse>,
    @field:Schema(description = "Whether it closes the loan.")
    val clears: Boolean,
    @field:Schema(
        description =
            "Whether the loan gets another schedule for what is left. A payment that is not more " +
                "than what is asked for next leaves the schedule as it is.",
    )
    val changesSchedule: Boolean,
    val before: ComingInstalmentsResponse,
    val after: ComingInstalmentsResponse,
)

internal fun LoanPayments.toResponse(currencyCode: String) =
    LoanPaymentsResponse(
        instalmentsPaid = paid,
        instalments = scheduled,
        nextDueOn = next?.dueOn,
        nextDueAmount = next?.amount?.inCurrency(currencyCode),
    )

internal fun List<LoanArrears>.toResponse() =
    LoanArrearsSummaryResponse(
        map {
            LoanArrearsResponse(
                band = it.band,
                fromDays = it.band.fromDays,
                toDays = it.band.toDays,
                currencyCode = it.currencyCode,
                loans = it.loans,
                overdue = it.overdue.inCurrency(it.currencyCode),
                outstandingPrincipal = it.outstandingPrincipal.inCurrency(it.currencyCode),
            )
        },
    )

internal fun RepaymentOutlook.toResponse(): RepaymentOutlookResponse {
    val loan = of.loan
    val coming = of.schedule.filter { it.dueOn > of.today }
    val left =
        when {
            clears -> emptyList()
            else -> plan.schedule ?: coming
        }
    return RepaymentOutlookResponse(
        loanId = loan.id,
        on = of.today,
        currencyCode = loan.currencyCode,
        amount = plan.parts.total.inCurrency(loan.currencyCode),
        parts = plan.parts.toResponse(loan.currencyCode),
        charges = plan.charges.map { it.toResponse(loan.currencyCode) },
        clears = clears,
        changesSchedule = plan.schedule != null,
        before = coming.toComing(loan.currencyCode),
        after = left.toComing(loan.currencyCode),
    )
}

internal fun List<LoanInstalment>.toComing(currencyCode: String) =
    ComingInstalmentsResponse(
        instalments = size,
        nextDueOn = firstOrNull()?.dueOn,
        nextInstalment = firstOrNull()?.principalAndInterest?.inCurrency(currencyCode),
        endsOn = lastOrNull()?.dueOn,
    )
