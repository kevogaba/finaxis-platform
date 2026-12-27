package com.finaxis.platform.payments.adapter.inbound.web.dto

import com.finaxis.platform.payments.application.cheque.Cheque
import com.finaxis.platform.payments.application.cheque.ChequeDetails
import com.finaxis.platform.payments.application.cheque.ReceiveCheque
import com.finaxis.platform.payments.domain.ChequeBounceReason
import com.finaxis.platform.payments.domain.ChequeDirection
import com.finaxis.platform.payments.domain.ChequeStatus
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** A cheque a member hands in. Its drawer is personal data: [toString] leaves it out. */
data class ReceiveChequeRequest(
    @field:NotNull
    @field:Schema(description = "The approved cheque clearing account where it waits.")
    val clearingAccountId: UUID?,
    @field:NotNull
    @field:Schema(description = "The approved bank account of the same branch it is paid into.")
    val bankAccountId: UUID?,
    @field:NotNull
    val memberId: UUID?,
    @field:NotNull
    @field:Pattern(regexp = PAYMENT_AMOUNT_PATTERN)
    @field:Schema(example = "1500.00")
    val amount: String?,
    @field:NotNull
    @field:Schema(example = "000123", description = "1 to 20 letters and digits.")
    val chequeNumber: String?,
    @field:NotNull
    @field:Schema(
        example = "01100",
        description = "The code of the bank it is drawn on, 1 to 20 letters and digits.",
    )
    val bankCode: String?,
    @field:NotNull
    @field:Schema(example = "24-12-2026", description = "Not after the business date.")
    val chequeDate: LocalDate?,
    @field:Schema(description = "Who drew it, 1 to 200 characters.")
    val drawer: String?,
) {
    override fun toString(): String = "ReceiveChequeRequest(memberId=$memberId)"
}

/** The cheque drawn for a payout. */
data class DrawChequeRequest(
    @field:NotNull
    @field:Schema(description = "The approved bank account it is drawn on.")
    val settlementAccountId: UUID?,
    @field:NotNull
    @field:Schema(example = "000456", description = "1 to 20 letters and digits.")
    val chequeNumber: String?,
)

/** Why the bank did not honour a cheque. */
data class BounceChequeRequest(
    @field:NotNull
    @field:Schema(description = "RECORDED_IN_ERROR charges nothing.")
    val reason: ChequeBounceReason?,
)

/** A cheque; its amounts are decimal strings of [currencyCode]. */
data class ChequeResponse(
    val id: UUID,
    @field:Schema(description = "IN for a member's cheque, OUT for one of the society.")
    val direction: ChequeDirection,
    val status: ChequeStatus,
    @field:Schema(description = "The receipt of a member's cheque.")
    val receiptId: UUID?,
    @field:Schema(description = "The payout of a cheque of the society.")
    val payoutId: UUID?,
    @field:Schema(example = "R00000042", description = "The number of that receipt or payout.")
    val number: String,
    val memberId: UUID?,
    val branchId: UUID,
    @field:Schema(example = "1500.00")
    val amount: String,
    val currencyCode: String,
    @field:Schema(description = "The bank account it is paid into, or drawn on.")
    val settlementAccountId: UUID,
    val chequeNumber: String,
    val bankCode: String?,
    val chequeDate: LocalDate,
    @field:Schema(description = "When it cleared, bounced, was presented or was cancelled.")
    val settledOn: LocalDate?,
    val settledJournalId: UUID?,
    val bounceReason: ChequeBounceReason?,
    @field:Schema(description = "What the member owes for a bounced cheque; null for nothing.")
    val bounceFee: String?,
    @field:Schema(description = "What they paid of it.")
    val bounceFeePaid: String?,
    val recordedBy: UUID?,
    val recordedAt: OffsetDateTime,
    val rowVersion: Long,
)

/** A cheque and who drew it. [toString] leaves the drawer out. */
data class ChequeDetailsResponse(
    val cheque: ChequeResponse,
    @field:Schema(description = "Shown only when one cheque is read.")
    val drawer: String?,
) {
    override fun toString(): String = "ChequeDetailsResponse(id=${cheque.id})"
}

/** The command; validation required every field it reads. */
internal fun ReceiveChequeRequest.toCommand() =
    ReceiveCheque(
        clearingAccountId = checkNotNull(clearingAccountId),
        bankAccountId = checkNotNull(bankAccountId),
        memberId = checkNotNull(memberId),
        amount = checkNotNull(amount).toBigDecimal(),
        number = checkNotNull(chequeNumber),
        bankCode = checkNotNull(bankCode),
        chequeDate = checkNotNull(chequeDate),
        drawer = drawer,
    )

internal fun Cheque.toResponse() =
    ChequeResponse(
        id = id,
        direction = direction,
        status = status,
        receiptId = receiptId,
        payoutId = payoutId,
        number = subject.number,
        memberId = subject.memberId,
        branchId = subject.branchId,
        amount = subject.amount.inCurrency(subject.currencyCode),
        currencyCode = subject.currencyCode,
        settlementAccountId = settlementAccountId,
        chequeNumber = number,
        bankCode = bankCode,
        chequeDate = chequeDate,
        settledOn = settledOn,
        settledJournalId = settledJournalId,
        bounceReason = bounce?.reason,
        bounceFee = bounce?.fee?.inCurrency(subject.currencyCode),
        bounceFeePaid =
            bounce
                ?.takeIf { it.fee != null }
                ?.feePaid
                ?.inCurrency(subject.currencyCode),
        recordedBy = recordedBy,
        recordedAt = recordedAt.atOffset(ZoneOffset.UTC),
        rowVersion = rowVersion,
    )

internal fun ChequeDetails.toResponse() = ChequeDetailsResponse(cheque.toResponse(), drawer)
