package com.finaxis.platform.payments.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.invalid
import com.finaxis.platform.payments.application.treasury.AccountFloat
import com.finaxis.platform.payments.application.treasury.NewTreasuryTransfer
import com.finaxis.platform.payments.application.treasury.TreasuryArrival
import com.finaxis.platform.payments.application.treasury.TreasuryEnd
import com.finaxis.platform.payments.application.treasury.TreasuryTransfer
import com.finaxis.platform.payments.domain.CashTransferStatus
import com.finaxis.platform.payments.domain.FloatPosition
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Money to move between a vault, a bank account and a float. Each end names one of its two. */
data class RequestTreasuryTransferRequest(
    @field:Schema(description = "The vault it leaves, or null when it leaves an account.")
    val fromTillId: UUID?,
    val fromSettlementAccountId: UUID?,
    @field:Schema(description = "The vault it goes to, or null when it goes to an account.")
    val toTillId: UUID?,
    val toSettlementAccountId: UUID?,
    @field:NotNull
    @field:Pattern(regexp = PAYMENT_AMOUNT_PATTERN)
    @field:Schema(example = "500000.00")
    val amount: String?,
    @field:NotNull
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(description = "The day it should have arrived.", example = "15-01-2027")
    val expectedOn: LocalDate?,
    @field:Schema(description = "Optional: 1 to 500 characters.")
    val reason: String?,
)

/** How the sender's bank or provider names the transfer. */
data class SendTreasuryTransferRequest(
    @field:Schema(description = "Optional: 1 to 100 characters, as the statement will show it.")
    val externalReference: String?,
)

/** What shows that a transfer arrived; one of the two. */
data class ReceiveTreasuryTransferRequest(
    @field:Pattern(regexp = PAYMENT_AMOUNT_PATTERN)
    @field:Schema(example = "500000.00", description = "Into a vault: what was counted.")
    val countedAmount: String?,
    @field:Schema(description = "Into an account: the line of its statement that shows it.")
    val statementLineId: UUID?,
)

/** A transfer between a vault, a bank account and a float. */
data class TreasuryTransferResponse(
    val id: UUID,
    val fromTillId: UUID?,
    val fromSettlementAccountId: UUID?,
    val toTillId: UUID?,
    val toSettlementAccountId: UUID?,
    val amount: String,
    val currencyCode: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val expectedOn: LocalDate,
    val status: CashTransferStatus,
    val requestReason: String?,
    val requestedBy: UUID,
    val requestedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
    val selfApproved: Boolean,
    val externalReference: String?,
    @field:Schema(description = "The journal that put it in transit.")
    val sentJournalEntryId: UUID?,
    val receivedBy: UUID?,
    val receivedAt: OffsetDateTime?,
    val receivedJournalEntryId: UUID?,
    val cancelledBy: UUID?,
    val cancelledAt: OffsetDateTime?,
    val cancelReason: String?,
    val rowVersion: Long,
)

/** What an account holds in the books, against its limits. */
data class SettlementFloatResponse(
    val settlementAccountId: UUID,
    val currencyCode: String,
    @field:Schema(example = "750000.00", description = "At the end of the business date.")
    val balance: String,
    val floatMinimum: String?,
    val floatMaximum: String?,
    val position: FloatPosition,
)

/** The transfer the request states. */
internal fun RequestTreasuryTransferRequest.toTransfer() =
    NewTreasuryTransfer(
        from = end(fromTillId, fromSettlementAccountId),
        to = end(toTillId, toSettlementAccountId),
        amount = checkNotNull(amount).toBigDecimal(),
        expectedOn = checkNotNull(expectedOn),
        reason = reason,
    )

/** What the request shows of the arrival. */
internal fun ReceiveTreasuryTransferRequest.toArrival() =
    TreasuryArrival(countedAmount?.toBigDecimal(), statementLineId)

private fun end(
    tillId: UUID?,
    accountId: UUID?,
): TreasuryEnd =
    when {
        tillId != null && accountId == null -> {
            TreasuryEnd.Vault(tillId)
        }

        tillId == null && accountId != null -> {
            TreasuryEnd.Account(accountId)
        }

        else -> {
            invalid(
                PaymentErrors.TRANSFER_INVALID,
                "Each end names either a vault or a settlement account.",
            )
        }
    }

/** The response of one treasury transfer. */
internal fun TreasuryTransfer.toResponse() =
    TreasuryTransferResponse(
        id = id,
        fromTillId = (from as? TreasuryEnd.Vault)?.id,
        fromSettlementAccountId = (from as? TreasuryEnd.Account)?.id,
        toTillId = (to as? TreasuryEnd.Vault)?.id,
        toSettlementAccountId = (to as? TreasuryEnd.Account)?.id,
        amount = amount.inCurrency(currencyCode),
        currencyCode = currencyCode,
        expectedOn = expectedOn,
        status = status,
        requestReason = requestReason,
        requestedBy = requestedBy,
        requestedAt = requestedAt.atOffset(ZoneOffset.UTC),
        decidedBy = decision?.by,
        decidedAt = decision?.at?.atOffset(ZoneOffset.UTC),
        decisionReason = decision?.reason,
        selfApproved = decision?.selfApproved == true,
        externalReference = externalReference,
        sentJournalEntryId = sentJournalId,
        receivedBy = receipt?.by,
        receivedAt = receipt?.at?.atOffset(ZoneOffset.UTC),
        receivedJournalEntryId = receipt?.journalEntryId,
        cancelledBy = cancellation?.by,
        cancelledAt = cancellation?.at?.atOffset(ZoneOffset.UTC),
        cancelReason = cancellation?.reason,
        rowVersion = rowVersion,
    )

/** The response of what one account holds. */
internal fun AccountFloat.toResponse(): SettlementFloatResponse {
    val currency = account.ledger.currencyCode
    return SettlementFloatResponse(
        settlementAccountId = account.id,
        currencyCode = currency,
        balance = balance.inCurrency(currency),
        floatMinimum = account.settings.floatMinimum?.inCurrency(currency),
        floatMaximum = account.settings.floatMaximum?.inCurrency(currency),
        position = position,
    )
}
