package com.finaxis.platform.deposits.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.deposits.application.query.EarlyEndingOutlook
import com.finaxis.platform.deposits.application.term.DepositTerm
import com.finaxis.platform.deposits.application.term.PlaceTermCommand
import com.finaxis.platform.deposits.application.term.TermFunding
import com.finaxis.platform.deposits.application.term.TermMaturity
import com.finaxis.platform.deposits.domain.DepositTermStatus
import com.finaxis.platform.deposits.domain.TermInstruction
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.time.LocalDate
import java.util.UUID

private const val MAX_SIGNATORIES = 50
private const val MAX_MONTHS = 600L

/** What becomes of the money of a term when it ends. */
data class TermMaturityRequest(
    @field:NotNull
    @field:Schema(
        description =
            "`ROLL_PRINCIPAL` places the principal again and leaves the interest in the " +
                "account; `ROLL_ALL` places both; `TRANSFER` moves everything to another " +
                "savings account of the member; `PAY_OUT` has the member paid. A call deposit " +
                "takes the last two only.",
    )
    val instruction: TermInstruction?,
    @field:Schema(description = "Exactly for `TRANSFER`: another savings account of the member.")
    val transferToSavingsAccountId: UUID? = null,
    @field:Size(max = MAX_SIGNATORIES)
    @field:Schema(
        description =
            "For `PAY_OUT` of a joint, group or company member: who signed, by member id.",
    )
    val signedBy: Set<UUID>? = null,
) {
    internal fun toMaturity() =
        TermMaturity(
            checkNotNull(instruction),
            transferToSavingsAccountId,
            signedBy.orEmpty(),
        )
}

/** Money to move into the term from another savings account of the member. */
data class TermFundingRequest(
    @field:NotNull
    val fromSavingsAccountId: UUID?,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "100000.00")
    val amount: String?,
) {
    internal fun toFunding() =
        TermFunding(checkNotNull(fromSavingsAccountId), checkNotNull(amount).toBigDecimal())
}

/** A term to place with the whole balance of the account. */
data class PlaceTermRequest(
    @field:Min(1)
    @field:Max(MAX_MONTHS)
    @field:Schema(
        example = "6",
        description = "How long a fixed deposit runs, within the product's limits.",
    )
    val months: Int? = null,
    @field:Valid
    @field:Schema(description = "Exactly for a fixed deposit.")
    val maturity: TermMaturityRequest? = null,
    @field:Valid
    @field:Schema(description = "Left out when the money is already in the account.")
    val funding: TermFundingRequest? = null,
) {
    internal fun toCommand() =
        PlaceTermCommand(months, maturity?.toMaturity(), funding?.toFunding())
}

/** One term of a fixed or call deposit. */
data class DepositTermResponse(
    val id: UUID,
    val savingsAccountId: UUID,
    @field:Schema(
        description =
            "`RUNNING`; `ROLLED` when its money was placed again; `ENDED` when it was moved or " +
                "paid as asked; `MATURED` when that could not be done and the money waits in " +
                "the account; `ENDED_EARLY`.",
    )
    val status: DepositTermStatus,
    @field:Schema(example = "100000.00")
    val principal: String,
    val currencyCode: String,
    @field:Schema(example = "10", description = "What the principal earns a year, all term long.")
    val ratePercent: String,
    @field:Schema(example = "50", description = "The part of its interest kept on ending early.")
    val earlyInterestPercent: String,
    val termMonths: Int?,
    val callNoticeDays: Int?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val placedOn: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(
        example = DATE_EXAMPLE,
        type = "string",
        description = "The first day it no longer earns; of a call deposit once it is called.",
    )
    val maturesOn: LocalDate?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val calledOn: LocalDate?,
    val instruction: TermInstruction?,
    val transferToSavingsAccountId: UUID?,
    val signedBy: Set<UUID>,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val endedOn: LocalDate?,
    @field:Schema(example = "1232.87", description = "What ending it early cost the member.")
    val forfeitedInterest: String?,
    @field:Schema(description = "The term whose money this one was placed with.")
    val rolledFromTermId: UUID?,
    val rowVersion: Long,
)

/** What ending the term that runs would come to if it were approved today. */
data class EarlyEndingOutlookResponse(
    val savingsAccountId: UUID,
    val termId: UUID,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val asOf: LocalDate,
    val currencyCode: String,
    @field:Schema(example = "100000.00")
    val principal: String,
    @field:Schema(example = "2465.75", description = "Earned so far and not paid yet.")
    val interestAmount: String,
    @field:Schema(example = "1232.87", description = "The part of it the member gives up.")
    val forfeitedAmount: String,
    @field:Schema(
        nullable = true,
        example = "15",
        description =
            "The tax on interest in force. Null when the regulatory pack states none: the " +
                "ending is then refused, because the interest can't be paid.",
    )
    val taxPercent: String?,
    @field:Schema(nullable = true, example = "184.93", description = "On what the member keeps.")
    val withholdingTaxAmount: String?,
    @field:Schema(
        nullable = true,
        example = "101047.95",
        description = "What the account would hold, free to use.",
    )
    val balanceAfter: String?,
    @field:Schema(
        description =
            "Whether the interest up to yesterday is not worked out yet. The figures are then " +
                "too low, and the ending is refused until it is.",
    )
    val interestBehind: Boolean,
) {
    override fun toString(): String = "EarlyEndingOutlookResponse(termId=$termId)"
}

/** The response of one outlook. */
internal fun EarlyEndingOutlook.toResponse() =
    EarlyEndingOutlookResponse(
        savingsAccountId = account.id,
        termId = term.id,
        asOf = asOf,
        currencyCode = term.currencyCode,
        principal = term.principal.inCurrency(term.currencyCode),
        interestAmount = interest.inCurrency(term.currencyCode),
        forfeitedAmount = forfeited.inCurrency(term.currencyCode),
        taxPercent = taxPercent?.asPercent(),
        withholdingTaxAmount = withholdingTax?.inCurrency(term.currencyCode),
        balanceAfter = balanceAfter?.inCurrency(term.currencyCode),
        interestBehind = interestBehind,
    )

/** The response of one term. */
internal fun DepositTerm.toResponse() =
    DepositTermResponse(
        id = id,
        savingsAccountId = depositAccountId,
        status = status,
        principal = principal.inCurrency(currencyCode),
        currencyCode = currencyCode,
        ratePercent = ratePercent.asPercent(),
        earlyInterestPercent = earlyInterestPercent.asPercent(),
        termMonths = termMonths,
        callNoticeDays = callNoticeDays,
        placedOn = placedOn,
        maturesOn = maturesOn,
        calledOn = calledOn,
        instruction = maturity?.instruction,
        transferToSavingsAccountId = maturity?.transferToAccountId,
        signedBy = maturity?.signedBy.orEmpty(),
        endedOn = endedOn,
        forfeitedInterest = forfeitedInterest?.inCurrency(currencyCode),
        rolledFromTermId = rolledFromTermId,
        rowVersion = rowVersion,
    )
