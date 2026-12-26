package com.finaxis.platform.shares.adapter.inbound.web.dto

import com.finaxis.platform.shares.application.query.NomineeDivision
import io.swagger.v3.oas.annotations.media.Schema
import java.util.UUID

/** What one nominee is to receive; their name is on the member's record. */
data class ShareNomineePartResponse(
    @field:Schema(description = "The nominee's id among the member's related parties.")
    val relatedPartyId: UUID,
    @field:Schema(example = "33.33", description = "The percentage the member named.")
    val percent: String,
    @field:Schema(example = "500.00", description = "What to transfer to them.")
    val amount: String,
)

/** How a dead member's share account divides among their nominees. */
data class ShareNomineeDivisionResponse(
    val shareAccountId: UUID,
    val memberId: UUID,
    val currencyCode: String,
    @field:Schema(example = "1500.00", description = "What is divided.")
    val totalAmount: String,
    @field:Schema(
        example = "500.00",
        description = "What transfers have taken out since the death was recorded.",
    )
    val transferredAmount: String,
    @field:Schema(example = "1000.00", description = "What the account still holds.")
    val remainingAmount: String,
    @field:Schema(example = "0.00", description = "What no nominee is named for.")
    val undividedAmount: String,
    val nominees: List<ShareNomineePartResponse>,
)

internal fun NomineeDivision.toResponse(): ShareNomineeDivisionResponse {
    val currency = account.currencyCode
    return ShareNomineeDivisionResponse(
        shareAccountId = account.id,
        memberId = account.memberId,
        currencyCode = currency,
        totalAmount = total.inCurrency(currency),
        transferredAmount = transferred.inCurrency(currency),
        remainingAmount = account.paidAmount.inCurrency(currency),
        undividedAmount = undivided.inCurrency(currency),
        nominees =
            parts.map {
                ShareNomineePartResponse(
                    relatedPartyId = it.relatedPartyId,
                    percent = it.percent.toPlainString(),
                    amount = it.amount.inCurrency(currency),
                )
            },
    )
}
