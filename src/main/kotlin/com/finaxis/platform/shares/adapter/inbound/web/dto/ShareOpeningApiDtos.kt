package com.finaxis.platform.shares.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.shares.application.account.MemberOpening
import com.finaxis.platform.shares.application.account.ShareOpeningTotal
import com.finaxis.platform.shares.application.account.StatedShareOpening
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What some of the members had paid for shares. */
data class StateShareOpeningLinesRequest(
    @field:NotNull
    @field:Size(min = 1, max = 500)
    val lines: List<@Valid ShareOpeningLineRequest>?,
) {
    override fun toString(): String = "StateShareOpeningLinesRequest"
}

/** What one member had paid for one product. */
data class ShareOpeningLineRequest(
    @field:NotNull
    val memberId: UUID?,
    @field:NotNull
    val shareProductId: UUID?,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(
        example = "1500.00",
        description = "In the product's currency. Zero takes the member out of the detail.",
    )
    val amount: String?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(
        type = "string",
        example = "14-02-2019",
        description = "When the member first paid, if known; not after the opening date.",
    )
    val firstPaidOn: LocalDate? = null,
) {
    override fun toString(): String = "ShareOpeningLineRequest"
}

/** The line as the service takes it. */
internal fun ShareOpeningLineRequest.toOpening() =
    MemberOpening(
        memberId = checkNotNull(memberId),
        shareProductId = checkNotNull(shareProductId),
        amount = BigDecimal(checkNotNull(amount)),
        firstPaidOn = firstPaidOn,
    )

/** What the whole detail of a batch totals. */
data class ShareOpeningTotalsResponse(
    val openingBalanceBatchId: UUID,
    @field:Schema(
        description =
            "One for each branch. The batch's `SHARE_CAPITAL` line of the branch must credit the " +
                "same amount before the batch is submitted.",
    )
    val totals: List<ShareOpeningTotalResponse>,
)

/** What a batch opens in one branch. */
data class ShareOpeningTotalResponse(
    val branchId: UUID,
    val currencyCode: String,
    @field:Schema(example = "250000.00")
    val amount: String,
    @field:Schema(description = "How many accounts the amount is spread over.")
    val accounts: Long,
)

/** The response of one total. */
internal fun ShareOpeningTotal.toResponse() =
    ShareOpeningTotalResponse(
        branchId = branchId,
        currencyCode = currencyCode,
        amount = amount.inCurrency(currencyCode),
        accounts = accounts,
    )

/** What one account opens with. */
data class ShareOpeningLineResponse(
    val shareAccountId: UUID,
    val accountNumber: String,
    val memberId: UUID,
    val shareProductId: UUID,
    val productCode: String,
    val branchId: UUID,
    @field:Schema(example = "1500.00")
    val amount: String,
    val currencyCode: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val firstPaidOn: LocalDate?,
) {
    override fun toString(): String = "ShareOpeningLineResponse(shareAccountId=$shareAccountId)"
}

/** The response of one line. */
internal fun StatedShareOpening.toResponse() =
    ShareOpeningLineResponse(
        shareAccountId = account.id,
        accountNumber = account.accountNumber,
        memberId = account.memberId,
        shareProductId = account.shareProductId,
        productCode = account.productCode,
        branchId = account.branchId,
        amount = amount.inCurrency(account.currencyCode),
        currencyCode = account.currencyCode,
        firstPaidOn = firstPaidOn,
    )
