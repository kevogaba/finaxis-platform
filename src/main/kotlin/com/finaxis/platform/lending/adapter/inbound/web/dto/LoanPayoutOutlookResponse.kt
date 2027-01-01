package com.finaxis.platform.lending.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.lending.application.payout.PayerBar
import com.finaxis.platform.lending.application.query.LoanPayoutOutlook
import io.swagger.v3.oas.annotations.media.Schema
import java.time.LocalDate
import java.util.UUID

/** What a payout would come to today. */
data class LoanPayoutOutlookResponse(
    val loanApplicationId: UUID,
    val currencyCode: String,
    @field:Schema(description = "What of the approved amount would be paid out.")
    val amount: String,
    @field:Schema(description = "What is left of the approved amount before it.")
    val available: String,
    @field:Schema(description = "Whether less than all that is left may be paid out.")
    val partsAllowed: Boolean,
    @field:Schema(description = "The product's charges that this payout takes.")
    val charges: List<QuotedChargeResponse>,
    @field:Schema(description = "What it adds to the principal.")
    val addedPrincipal: String,
    @field:Schema(description = "The earlier loan that it pays off; null when it pays none off.")
    val clearsLoanId: UUID?,
    @field:Schema(description = "What of it pays that loan off.")
    val cleared: String,
    @field:Schema(description = "What the member gets.")
    val net: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val firstDueOn: LocalDate,
    @field:Schema(description = "The instalments of the loan after it, those that passed too.")
    val instalments: List<LoanInstalmentResponse>,
    @field:Schema(
        description = "Why you may not be the one who pays it out; null when you may.",
    )
    val payerBar: PayerBar?,
)

internal fun LoanPayoutOutlook.toResponse(): LoanPayoutOutlookResponse {
    val currency = application.currencyCode
    val drawdown = planned.drawdown
    return LoanPayoutOutlookResponse(
        loanApplicationId = application.id,
        currencyCode = currency,
        amount = drawdown.amount.inCurrency(currency),
        available = planned.share.available.inCurrency(currency),
        partsAllowed = planned.share.inParts,
        charges = drawdown.charges.map { it.toResponse(currency) },
        addedPrincipal = drawdown.gross.inCurrency(currency),
        clearsLoanId = planned.replaced?.id,
        cleared = drawdown.cleared.inCurrency(currency),
        net = drawdown.net.inCurrency(currency),
        firstDueOn = planned.schedule.first().dueOn,
        instalments = planned.schedule.map { it.toResponse(currency) },
        payerBar = bar,
    )
}
