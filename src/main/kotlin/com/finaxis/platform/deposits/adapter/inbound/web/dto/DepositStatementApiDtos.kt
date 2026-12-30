package com.finaxis.platform.deposits.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.query.DepositStatementView
import com.finaxis.platform.deposits.application.query.MemberStatementQuery
import com.finaxis.platform.deposits.application.query.MemberStatementView
import com.finaxis.platform.deposits.application.query.StatedDeposit
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.DepositAmounts
import com.finaxis.platform.deposits.domain.DepositMovementType
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.SavingsPolicy
import io.swagger.v3.oas.annotations.media.Schema
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** One page of a deposit account's statement, oldest movement first. */
data class DepositStatementResponse(
    val depositAccountId: UUID,
    val accountNumber: String,
    val memberId: UUID,
    val currencyCode: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val from: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val to: LocalDate,
    @field:Schema(example = "1000.00", description = "What the account held before this page.")
    val openingBalance: String,
    @field:Schema(example = "1500.00", description = "What the account held after this page.")
    val closingBalance: String,
    @field:Schema(example = "500.00", description = HELD)
    val heldAmount: String,
    @field:Schema(example = "12.50", description = ACCRUED)
    val accruedInterest: String,
    val items: List<DepositStatementLineResponse>,
    @field:Schema(description = "Send it back as `cursor` for the next page; null on the last.")
    val nextCursor: String?,
)

/** One movement on a statement and the balance after it. */
data class DepositStatementLineResponse(
    val depositMovementId: UUID,
    val movementType: DepositMovementType,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val valueDate: LocalDate,
    @field:Schema(example = "500.00", description = "Negative when it left the account.")
    val amount: String,
    @field:Schema(example = "1500.00")
    val balance: String,
    val journalEntryId: UUID,
)

/** The response of one page, with money held for the member shown positive as elsewhere. */
internal fun DepositStatementView.toResponse(): DepositStatementResponse {
    fun shown(signed: BigDecimal) = signed.negate().inCurrency(account.currencyCode)
    return DepositStatementResponse(
        depositAccountId = account.id,
        accountNumber = account.accountNumber,
        memberId = account.memberId,
        currencyCode = account.currencyCode,
        from = statement.fromDate,
        to = statement.toDate,
        openingBalance = shown(statement.openingSigned),
        closingBalance = shown(statement.closingSigned),
        heldAmount = account.held.total.inCurrency(account.currencyCode),
        accruedInterest = account.earned(),
        items =
            statement.movements.map {
                DepositStatementLineResponse(
                    depositMovementId = it.movementId,
                    movementType = DepositMovementType.valueOf(checkNotNull(it.narrative)),
                    valueDate = it.postingDate,
                    amount = shown(it.signedAmount),
                    balance = shown(it.runningBalanceSigned),
                    journalEntryId = checkNotNull(it.journalEntryId),
                )
            },
        nextCursor = statement.nextPageToken,
    )
}

/** All that a member holds, the two families apart. */
data class MemberDepositStatementResponse(
    val memberId: UUID,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val from: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val to: LocalDate,
    @field:Schema(
        description = "Non-withdrawable deposits; null for a caller without `bosa_deposit.view`.",
    )
    val bosa: ApiPage<StatedDepositResponse>?,
    @field:Schema(description = "Savings; null for a caller without `savings.view`.")
    val savings: ApiPage<StatedDepositResponse>?,
)

/** One account on a member's statement; amounts are strings of [currencyCode]. */
data class StatedDepositResponse(
    val depositAccountId: UUID,
    val accountNumber: String,
    val productName: String,
    val productType: DepositProductType,
    val branchId: UUID,
    val status: DepositAccountStatus,
    val currencyCode: String,
    @field:Schema(example = "1000.00", description = "What the account held before `from`.")
    val openingBalance: String,
    @field:Schema(example = "1500.00", description = "What the account held at the end of `to`.")
    val closingBalance: String,
    @field:Schema(example = "500.00", description = HELD)
    val heldAmount: String,
    @field:Schema(example = "12.50", description = ACCRUED)
    val accruedInterest: String,
)

/** The response of a member's statement in the window and page of [query]. */
internal fun MemberStatementView.toResponse(query: MemberStatementQuery) =
    MemberDepositStatementResponse(
        memberId = memberId,
        from = query.from,
        to = query.to,
        bosa = sections[BosaPolicy]?.toResponse(query),
        savings = sections[SavingsPolicy]?.toResponse(query),
    )

private fun DepositPage<StatedDeposit>.toResponse(query: MemberStatementQuery) =
    apiPageOf(
        items = items.map { it.toResponse() },
        number = query.page,
        size = query.size,
        totalItems = totalItems,
    )

private fun StatedDeposit.toResponse() =
    StatedDepositResponse(
        depositAccountId = account.id,
        accountNumber = account.accountNumber,
        productName = account.productName,
        productType = account.productType,
        branchId = account.branchId,
        status = account.status,
        currencyCode = account.currencyCode,
        openingBalance = balances.opening.inCurrency(account.currencyCode),
        closingBalance = balances.closing.inCurrency(account.currencyCode),
        heldAmount = account.held.total.inCurrency(account.currencyCode),
        accruedInterest = account.earned(),
    )

private fun DepositAccount.earned() =
    DepositAmounts.postable(accruedInterest, currencyCode).inCurrency(currencyCode)

private const val HELD = "What pledges and legal orders keep in the account now."
private const val ACCRUED =
    "Interest earned up to now and not yet added, in whole minor units. Always zero for member " +
        "deposits, whose interest is declared once a year."
