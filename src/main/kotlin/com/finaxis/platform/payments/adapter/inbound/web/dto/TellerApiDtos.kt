package com.finaxis.platform.payments.adapter.inbound.web.dto

import com.finaxis.platform.payments.application.teller.TakeCash
import com.finaxis.platform.payments.application.teller.TellerApproval
import com.finaxis.platform.payments.application.teller.TellerRequest
import com.finaxis.platform.payments.domain.TellerApprovalStatus
import com.finaxis.platform.payments.domain.TellerOperation
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Cash a member hands over. What the payer gave is personal data: [toString] leaves it out. */
data class TakeCashRequest(
    @field:NotNull
    val memberId: UUID?,
    @field:NotNull
    @field:Pattern(regexp = PAYMENT_AMOUNT_PATTERN)
    @field:Schema(example = "1500.00")
    val amount: String?,
    @field:NotNull
    @field:Schema(
        example = "SLIP-000123",
        description =
            "The number of the deposit slip, 1 to 100 characters. It is taken once at the session.",
    )
    val reference: String?,
    @field:Schema(description = "Who paid, when it was another person, 1 to 200 characters.")
    val payerReference: String?,
    @field:Valid
    @field:Schema(description = "Omit to follow the order in the by-laws.")
    val split: ReceiptSplitRequest?,
    @field:Schema(description = "The approval of an amount above the teller's own limit.")
    val tellerApprovalId: UUID?,
) {
    override fun toString(): String = "TakeCashRequest(memberId=$memberId)"
}

/** A payout to pay in cash. */
data class PayCashRequest(
    @field:NotNull
    @field:Schema(description = "An APPROVED payout in cash.")
    val payoutId: UUID?,
    @field:Schema(description = "The approval of an amount above the teller's own limit.")
    val tellerApprovalId: UUID?,
)

/** Cash above the teller's own limit, for another person to allow. */
data class RequestTellerApprovalRequest(
    @field:NotNull
    val operation: TellerOperation?,
    @field:Schema(description = "For a RECEIPT only.")
    val memberId: UUID?,
    @field:Pattern(regexp = PAYMENT_AMOUNT_PATTERN)
    @field:Schema(example = "250000.00", description = "For a RECEIPT only.")
    val amount: String?,
    @field:Schema(description = "For a PAYOUT only, whose member and amount it takes.")
    val payoutId: UUID?,
)

/** The reason a request is refused for; the service requires and bounds it. */
data class TellerReasonRequest(
    @field:Schema(description = "1 to 500 characters.")
    val reason: String?,
)

/** A request to take or pay cash above a teller's limit; [amount] is a decimal string. */
data class TellerApprovalResponse(
    val id: UUID,
    val tillSessionId: UUID,
    val operation: TellerOperation,
    val memberId: UUID,
    val payoutId: UUID?,
    @field:Schema(example = "250000.00")
    val amount: String,
    val currencyCode: String,
    @field:Schema(description = "The receipt it was used for.")
    val receiptId: UUID?,
    @field:Schema(description = "APPROVED is good for one act, until its session is closed.")
    val status: TellerApprovalStatus,
    val requestedBy: UUID,
    val requestedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    @field:Schema(description = "Null in the answer of a change; the reads show it.")
    val decisionReason: String?,
    val selfApproved: Boolean,
    val rowVersion: Long,
)

/** The command; validation required every field it reads. */
internal fun TakeCashRequest.toCommand(sessionId: UUID) =
    TakeCash(
        sessionId = sessionId,
        memberId = checkNotNull(memberId),
        amount = checkNotNull(amount).toBigDecimal(),
        reference = checkNotNull(reference),
        payerReference = payerReference,
        split = split?.toSplit(),
        approvalId = tellerApprovalId,
    )

internal fun RequestTellerApprovalRequest.toCommand() =
    TellerRequest(checkNotNull(operation), memberId, amount?.toBigDecimal(), payoutId)

internal fun TellerApproval.toResponse() =
    TellerApprovalResponse(
        id = id,
        tillSessionId = tillSessionId,
        operation = act.operation,
        memberId = act.memberId,
        payoutId = act.payoutId,
        amount = act.amount.inCurrency(act.currencyCode),
        currencyCode = act.currencyCode,
        receiptId = receiptId,
        status = status,
        requestedBy = requestedBy,
        requestedAt = requestedAt.atOffset(ZoneOffset.UTC),
        decidedBy = decidedBy,
        decidedAt = decidedAt?.atOffset(ZoneOffset.UTC),
        decisionReason = decisionReason,
        selfApproved = selfApproved,
        rowVersion = rowVersion,
    )
