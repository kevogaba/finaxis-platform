package com.finaxis.platform.shares.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.shares.application.query.ShareStatementView
import com.finaxis.platform.shares.domain.ShareMovementType
import io.swagger.v3.oas.annotations.media.Schema
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** One page of a share account's statement, oldest movement first. */
data class ShareStatementResponse(
    val shareAccountId: UUID,
    val accountNumber: String,
    val memberId: UUID,
    val currencyCode: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val from: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val to: LocalDate,
    @field:Schema(example = "1000.00", description = "What was paid up before this page.")
    val openingBalance: String,
    @field:Schema(example = "1500.00", description = "What was paid up after this page.")
    val closingBalance: String,
    val items: List<ShareStatementLineResponse>,
    @field:Schema(description = "Send it back as `cursor` for the next page; null on the last.")
    val nextCursor: String?,
)

/** One movement on a statement and the balance after it. */
data class ShareStatementLineResponse(
    val shareMovementId: UUID,
    val movementType: ShareMovementType,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val valueDate: LocalDate,
    @field:Schema(example = "500.00", description = "Signed: negative when shares leave.")
    val amount: String,
    @field:Schema(example = "1500.00")
    val balance: String,
    val journalEntryId: UUID,
)

/** The response of one page, with shares held shown positive as on every other share route. */
internal fun ShareStatementView.toResponse(): ShareStatementResponse {
    fun shown(signed: BigDecimal) = signed.negate().inCurrency(account.currencyCode)
    return ShareStatementResponse(
        shareAccountId = account.id,
        accountNumber = account.accountNumber,
        memberId = account.memberId,
        currencyCode = account.currencyCode,
        from = statement.fromDate,
        to = statement.toDate,
        openingBalance = shown(statement.openingSigned),
        closingBalance = shown(statement.closingSigned),
        items =
            statement.movements.map {
                ShareStatementLineResponse(
                    shareMovementId = it.movementId,
                    movementType = ShareMovementType.valueOf(checkNotNull(it.narrative)),
                    valueDate = it.postingDate,
                    amount = shown(it.signedAmount),
                    balance = shown(it.runningBalanceSigned),
                    journalEntryId = checkNotNull(it.journalEntryId),
                )
            },
        nextCursor = statement.nextPageToken,
    )
}
