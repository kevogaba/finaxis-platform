package com.finaxis.platform.lending.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.lending.application.applications.LoanApplicationTarget
import com.finaxis.platform.lending.application.payout.LoanDisbursement
import com.finaxis.platform.lending.application.payout.LoanPayout
import com.finaxis.platform.lending.application.payout.PayOutLoanCommand
import com.finaxis.platform.lending.domain.LoanApplicationStatus
import com.finaxis.platform.lending.domain.LoanDisbursementStatus
import com.finaxis.platform.lending.domain.LoanPayoutChannel
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** Pay out an accepted loan. */
data class PayOutLoanRequest(
    @field:NotNull
    @field:Min(0)
    @field:Schema(description = "The version of the application you read.")
    val rowVersion: Long?,
    @field:NotNull
    @field:Schema(description = "How it reaches the member. No loan is paid out in cash.")
    val channel: LoanPayoutChannel?,
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(
        description =
            "What of the approved amount to pay out now; omitted, all that is left. Less only " +
                "where the product pays in parts.",
        example = "50000.00",
    )
    val amount: String? = null,
)

/** What a payout did. */
data class LoanPayoutResponse(
    val loanApplicationId: UUID,
    val status: LoanApplicationStatus,
    @field:Schema(description = "The version of the application now.")
    val rowVersion: Long,
    val loanId: UUID,
    val disbursement: LoanDisbursementResponse,
)

/** One payout of a loan. */
data class LoanDisbursementResponse(
    val id: UUID,
    @field:Schema(description = "Its number among the payouts of the loan.")
    val trancheNumber: Int,
    @field:Schema(description = "What it added to the principal, charges included.")
    val grossAmount: String,
    @field:Schema(description = "The charges it bore.")
    val chargesAmount: String,
    @field:Schema(description = "What cleared an earlier loan.")
    val clearedAmount: String,
    @field:Schema(description = "What the member got.")
    val netAmount: String,
    val channel: LoanPayoutChannel?,
    @field:Schema(description = "The savings account it went into.")
    val depositAccountId: UUID?,
    @field:Schema(description = "The payout that carries it.")
    val payoutId: UUID?,
    val authorisedBy: UUID,
    val status: LoanDisbursementStatus,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val returnedOn: LocalDate?,
    val createdAt: OffsetDateTime,
)

internal fun PayOutLoanRequest.toCommand(id: UUID) =
    PayOutLoanCommand(
        target = LoanApplicationTarget(id, checkNotNull(rowVersion)),
        channel = checkNotNull(channel),
        amount = amount?.toBigDecimal(),
    )

internal fun LoanPayout.toResponse() =
    LoanPayoutResponse(
        loanApplicationId = application.id,
        status = application.status,
        rowVersion = application.rowVersion,
        loanId = disbursement.loanId,
        disbursement = disbursement.toResponse(application.currencyCode),
    )

internal fun LoanDisbursement.toResponse(currencyCode: String) =
    LoanDisbursementResponse(
        id = id,
        trancheNumber = tranche,
        grossAmount = amounts.gross.inCurrency(currencyCode),
        chargesAmount = amounts.charges.inCurrency(currencyCode),
        clearedAmount = amounts.cleared.inCurrency(currencyCode),
        netAmount = amounts.net.inCurrency(currencyCode),
        channel = route?.channel,
        depositAccountId = route?.depositAccountId,
        payoutId = route?.payoutId,
        authorisedBy = authorisedBy,
        status = status,
        returnedOn = returnedOn,
        createdAt = createdAt.atUtc(),
    )
