package com.finaxis.platform.deposits.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.deposits.application.account.PayWithdrawalCommand
import com.finaxis.platform.deposits.application.account.SavingsWithdrawal
import com.finaxis.platform.deposits.application.query.WithdrawalOutlook
import com.finaxis.platform.deposits.domain.WithdrawalStatus
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

private const val MAX_SIGNATORIES = 50
private const val CHANNEL =
    "How the member is paid; left out, the way they prefer, which is cash until they have a " +
        "payout account."
private const val SIGNED_BY =
    "The signatories who signed, by member id: for a joint, group or company member."

/** Savings to pay to their member now; the amount is a string of the account's currency. */
data class WithdrawSavingsRequest(
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "1500.00")
    val amount: String?,
    @field:Schema(description = CHANNEL)
    val channel: PayoutChannel? = null,
    @field:Size(max = MAX_SIGNATORIES)
    @field:Schema(description = SIGNED_BY)
    val signedBy: Set<UUID>? = null,
) {
    internal fun money(): BigDecimal = checkNotNull(amount).toBigDecimal()

    internal fun toCommand() = PayWithdrawalCommand(channel, signedBy.orEmpty())
}

/** A withdrawal the member announces; the amount is a string of the account's currency. */
data class GiveWithdrawalNoticeRequest(
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "250000.00")
    val amount: String?,
) {
    internal fun money(): BigDecimal = checkNotNull(amount).toBigDecimal()
}

/** How to pay a withdrawal that was announced. */
data class PayWithdrawalNoticeRequest(
    @field:Schema(description = CHANNEL)
    val channel: PayoutChannel? = null,
    @field:Size(max = MAX_SIGNATORIES)
    @field:Schema(description = SIGNED_BY)
    val signedBy: Set<UUID>? = null,
) {
    internal fun toCommand() = PayWithdrawalCommand(channel, signedBy.orEmpty())
}

/** Savings a member took out, or announced that they will. */
data class SavingsWithdrawalResponse(
    val id: UUID,
    val savingsAccountId: UUID,
    val accountNumber: String,
    val memberId: UUID,
    val branchId: UUID,
    @field:Schema(example = "1500.00")
    val amount: String,
    @field:Schema(example = "KES")
    val currencyCode: String,
    @field:Schema(
        description =
            "`NOTICE` until it is paid or taken back; `POSTED` once the money left the account; " +
                "`RETURNED` when it is in the account again because the payout failed.",
    )
    val status: WithdrawalStatus,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val noticeGivenOn: LocalDate?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(
        example = DATE_EXAMPLE,
        type = "string",
        description = "The first day an announced withdrawal is paid.",
    )
    val availableOn: LocalDate?,
    @field:Schema(description = "How it was to be paid when it left the account.")
    val channel: PayoutChannel?,
    val signedBy: Set<UUID>,
    val movementId: UUID?,
    @field:Schema(description = "The payout, whose own state says whether the member has it.")
    val payoutId: UUID?,
    val requestedBy: UUID,
    val requestedAt: Instant,
    val rowVersion: Long,
)

/** The response of one withdrawal or notice. */
internal fun SavingsWithdrawal.toResponse() =
    SavingsWithdrawalResponse(
        id = id,
        savingsAccountId = depositAccountId,
        accountNumber = accountNumber,
        memberId = memberId,
        branchId = branchId,
        amount = amount.inCurrency(currencyCode),
        currencyCode = currencyCode,
        status = status,
        noticeGivenOn = notice?.givenOn,
        availableOn = notice?.availableOn,
        channel = payment?.channel,
        signedBy = payment?.signedBy.orEmpty(),
        movementId = payment?.movementId,
        payoutId = payment?.payoutId,
        requestedBy = requestedBy,
        requestedAt = requestedAt,
        rowVersion = rowVersion,
    )

/** What a withdrawal of an account would meet now; amounts are strings of its currency. */
data class WithdrawalOutlookResponse(
    val savingsAccountId: UUID,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val asOf: LocalDate,
    @field:Schema(example = "KES")
    val currencyCode: String,
    @field:Schema(example = "42350.00")
    val balance: String,
    @field:Schema(example = "42350.00", description = "The balance less what is held.")
    val available: String,
    @field:Schema(example = "1000.00", description = "What must stay in the account.")
    val minimumBalance: String?,
    @field:Schema(
        example = "41350.00",
        description = "The most that can be taken out now; zero while there are `refusals`.",
    )
    val maximum: String,
    @field:Schema(
        example = "50.00",
        description =
            "Charged for the withdrawal out of what is left, as much of it as there is; null " +
                "for nothing.",
    )
    val charge: String?,
    @field:Schema(description = "How many a month the product allows; null for any number.")
    val monthlyLimit: Int?,
    val madeThisMonth: Int,
    @field:Schema(
        example = "200000.00",
        description = "Above it the by-laws ask for `notice_days` of notice; null for no notice.",
    )
    val noticeAbove: String?,
    val noticeDays: Int?,
    @field:Schema(description = "How many must sign; null for an individual.")
    val requiredSignatories: Int?,
    @field:Schema(description = "Who can sign, by member id; empty for an individual.")
    val signatoryMemberIds: Set<UUID>,
    @field:Schema(
        description = "The codes any withdrawal is refused with now; empty when one is possible.",
    )
    val refusals: List<String>,
)

/** The response of what a withdrawal would meet. */
internal fun WithdrawalOutlook.toResponse() =
    WithdrawalOutlookResponse(
        savingsAccountId = account.id,
        asOf = asOf,
        currencyCode = account.currencyCode,
        balance = account.ledgerBalance.inCurrency(account.currencyCode),
        available = account.available.inCurrency(account.currencyCode),
        minimumBalance = minimumBalance?.inCurrency(account.currencyCode),
        maximum = maximum.inCurrency(account.currencyCode),
        charge = charge?.inCurrency(account.currencyCode),
        monthlyLimit = monthlyLimit,
        madeThisMonth = madeThisMonth,
        noticeAbove = notice?.above?.amount?.inCurrency(account.currencyCode),
        noticeDays = notice?.days,
        requiredSignatories = mandate?.requiredSignatories,
        signatoryMemberIds = mandate?.signatoryMemberIds.orEmpty(),
        refusals = refusals,
    )
