package com.finaxis.platform.payments.adapter.inbound.web.dto

import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.payments.application.receipt.ApplyHeldMoney
import com.finaxis.platform.payments.application.receipt.HeldForMember
import com.finaxis.platform.payments.application.receipt.PayHeldMoneyBack
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import java.util.UUID

/** Money held for a member, to pay what they owe. */
data class ApplyHeldMoneyRequest(
    @field:NotNull
    @field:Schema(description = "The branch whose books hold it.")
    val branchId: UUID?,
    @field:NotNull
    @field:Pattern(regexp = PAYMENT_AMOUNT_PATTERN)
    @field:Schema(example = "200.00", description = "All of it must have something to pay.")
    val amount: String?,
    @field:NotNull
    @field:Schema(
        description = "Your own name for this act, 1 to 100 characters; it is applied once.",
    )
    val reference: String?,
    @field:Valid
    @field:Schema(description = "Omit to follow the order in the by-laws.")
    val split: ReceiptSplitRequest?,
)

/** Money held for a member, to pay back to them. */
data class PayHeldMoneyBackRequest(
    @field:NotNull
    @field:Schema(description = "The branch whose books hold it.")
    val branchId: UUID?,
    @field:NotNull
    @field:Pattern(regexp = PAYMENT_AMOUNT_PATTERN)
    @field:Schema(example = "200.00")
    val amount: String?,
    @field:NotNull
    @field:Schema(description = "Your own name for this act, 1 to 100 characters; it pays once.")
    val reference: String?,
    @field:Schema(description = "Omit for the way the member prefers.")
    val channel: PayoutChannel?,
)

/** What is held for a member, one entry for each branch whose books hold some. */
data class HeldMoneyResponse(
    val memberId: UUID,
    val currencyCode: String,
    val branches: List<HeldInBranchResponse>,
)

/** What one branch holds; [amount] is a decimal string. */
data class HeldInBranchResponse(
    val branchId: UUID,
    @field:Schema(example = "200.00")
    val amount: String,
)

internal fun ApplyHeldMoneyRequest.toCommand(memberId: UUID) =
    ApplyHeldMoney(
        memberId = memberId,
        branchId = checkNotNull(branchId),
        amount = checkNotNull(amount).toBigDecimal(),
        reference = checkNotNull(reference),
        split = split?.toSplit(),
    )

internal fun PayHeldMoneyBackRequest.toCommand(memberId: UUID) =
    PayHeldMoneyBack(
        memberId = memberId,
        branchId = checkNotNull(branchId),
        amount = checkNotNull(amount).toBigDecimal(),
        reference = checkNotNull(reference),
        channel = channel,
    )

internal fun HeldForMember.toResponse() =
    HeldMoneyResponse(
        memberId = memberId,
        currencyCode = currencyCode,
        branches =
            branches.map {
                HeldInBranchResponse(it.branchId, it.amount.inCurrency(currencyCode))
            },
    )
