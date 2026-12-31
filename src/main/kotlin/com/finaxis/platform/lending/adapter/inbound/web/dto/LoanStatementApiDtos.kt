package com.finaxis.platform.lending.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.lending.application.query.LoanStatementView
import com.finaxis.platform.lending.domain.LoanMovementType
import io.swagger.v3.oas.annotations.media.Schema
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** One page of what moved the principal of a loan, oldest first. */
data class LoanStatementResponse(
    val loanId: UUID,
    val loanNumber: String,
    val memberId: UUID,
    val currencyCode: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val from: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val to: LocalDate,
    @field:Schema(example = "80000.00", description = "The principal owed before this page.")
    val openingBalance: String,
    @field:Schema(example = "70000.00", description = "The principal owed after this page.")
    val closingBalance: String,
    val items: List<LoanStatementLineResponse>,
    @field:Schema(description = "Send it back as `cursor` for the next page; null on the last.")
    val nextCursor: String?,
)

/** One movement on a statement and the principal owed after it. */
data class LoanStatementLineResponse(
    val loanMovementId: UUID,
    val movementType: LoanMovementType,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val valueDate: LocalDate,
    @field:Schema(example = "-10000.00", description = "Negative when it was paid.")
    val amount: String,
    @field:Schema(example = "70000.00")
    val balance: String,
    val journalEntryId: UUID,
)

/** The response of one page. */
internal fun LoanStatementView.toResponse(): LoanStatementResponse {
    fun shown(amount: BigDecimal) = amount.inCurrency(loan.currencyCode)
    return LoanStatementResponse(
        loanId = loan.id,
        loanNumber = loan.loanNumber,
        memberId = loan.memberId,
        currencyCode = loan.currencyCode,
        from = statement.fromDate,
        to = statement.toDate,
        openingBalance = shown(statement.openingSigned),
        closingBalance = shown(statement.closingSigned),
        items =
            statement.movements.map {
                LoanStatementLineResponse(
                    loanMovementId = it.movementId,
                    // The provider states each movement's type as its narrative.
                    movementType = LoanMovementType.valueOf(checkNotNull(it.narrative)),
                    valueDate = it.postingDate,
                    amount = shown(it.signedAmount),
                    balance = shown(it.runningBalanceSigned),
                    journalEntryId = checkNotNull(it.journalEntryId),
                )
            },
        nextCursor = statement.nextPageToken,
    )
}
