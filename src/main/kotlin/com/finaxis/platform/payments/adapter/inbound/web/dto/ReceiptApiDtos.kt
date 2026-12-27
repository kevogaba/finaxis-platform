package com.finaxis.platform.payments.adapter.inbound.web.dto

import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.payments.application.receipt.Receipt
import com.finaxis.platform.payments.application.receipt.ReceiptDetails
import com.finaxis.platform.payments.application.receipt.ReceiptPart
import com.finaxis.platform.payments.application.receipt.ReceiptReversal
import com.finaxis.platform.payments.application.receipt.ReceiptSlip
import com.finaxis.platform.payments.application.receipt.ReceiptWithParts
import com.finaxis.platform.payments.application.receipt.RecordReceipt
import com.finaxis.platform.payments.domain.ReceiptChannel
import com.finaxis.platform.payments.domain.ReceiptPartType
import com.finaxis.platform.payments.domain.ReceiptReversalOutcome
import com.finaxis.platform.payments.domain.ReceiptReversalStatus
import com.finaxis.platform.payments.domain.ReceiptSource
import com.finaxis.platform.payments.domain.ReceiptSplit
import com.finaxis.platform.payments.domain.ReceiptStatus
import com.finaxis.platform.payments.domain.RequestedPart
import com.finaxis.platform.payments.domain.RequestedSplit
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** The receipts that prove no payment. */
private val UNDONE = setOf(ReceiptStatus.REVERSED, ReceiptStatus.BOUNCED)

/** The most parts a stated split has. */
internal const val MAX_PARTS = 50

/** One part of a stated split. */
data class ReceiptPartRequest(
    @field:NotNull
    @field:Schema(description = "FEE, LOAN, SHARES or DEPOSIT.")
    val type: ObligationType?,
    @field:NotNull
    @field:Schema(description = "The product's own name for what is paid, as it lists it.")
    val reference: String?,
    @field:NotNull
    @field:Pattern(regexp = PAYMENT_AMOUNT_PATTERN)
    @field:Schema(example = "500.00")
    val amount: String?,
)

/** How a person says a payment is to be split. The parts and [held] add up to its amount. */
data class ReceiptSplitRequest(
    @field:NotNull
    @field:Size(max = MAX_PARTS)
    val parts: List<@Valid ReceiptPartRequest>?,
    @field:Pattern(regexp = PAYMENT_AMOUNT_PATTERN)
    @field:Schema(example = "0.00", description = "What to hold for the member; zero if omitted.")
    val held: String?,
)

/** Money that arrived. What the payer typed is personal data: [toString] leaves it out. */
data class RecordReceiptRequest(
    @field:NotNull
    @field:Schema(description = "The approved bank account or mobile-money float it came to.")
    val settlementAccountId: UUID?,
    @field:Schema(
        description =
            "Who paid. Omit it when nobody knows: the money waits in suspense, without a split.",
    )
    val memberId: UUID?,
    @field:Schema(
        description =
            "The employer that paid it for its staff, in place of a member and without a " +
                "split. The money waits for the employer's remittance file.",
    )
    val employerId: UUID?,
    @field:NotNull
    @field:Pattern(regexp = PAYMENT_AMOUNT_PATTERN)
    @field:Schema(example = "1500.00")
    val amount: String?,
    @field:NotNull
    @field:Schema(
        example = "RKT6XPL2QW",
        description =
            "The reference of the bank or provider, 1 to 100 characters. Its payment is " +
                "recorded once for the account.",
    )
    val reference: String?,
    @field:Schema(
        example = "24-12-2026",
        description = "The day the money moved; the business date when omitted.",
    )
    val valueDate: LocalDate?,
    @field:Schema(description = "Who paid or what they typed, 1 to 200 characters.")
    val payerReference: String?,
    @field:Valid
    @field:Schema(description = "Omit to follow the order in the by-laws.")
    val split: ReceiptSplitRequest?,
) {
    override fun toString(): String =
        "RecordReceiptRequest(settlementAccountId=$settlementAccountId)"
}

/** The reason of an act on a receipt; the service requires and bounds it. */
data class ReceiptReasonRequest(
    @field:Schema(description = "1 to 500 characters.")
    val reason: String?,
)

/** Money received; [amount] is a decimal string of [currencyCode]. */
data class ReceiptResponse(
    val id: UUID,
    @field:Schema(example = "R00000042")
    val receiptNumber: String,
    val channel: ReceiptChannel,
    val branchId: UUID,
    val settlementAccountId: UUID?,
    @field:Schema(description = "The session of the teller who took it, for cash.")
    val tillSessionId: UUID?,
    val memberId: UUID?,
    @field:Schema(description = "The employer that paid it, for its staff to share.")
    val employerId: UUID?,
    @field:Schema(description = "The employer's payment this is a member's part of.")
    val parentReceiptId: UUID?,
    @field:Schema(example = "1500.00")
    val amount: String,
    val currencyCode: String,
    val businessDate: LocalDate,
    @field:Schema(description = "The day the bank or provider says the money moved.")
    val valueDate: LocalDate,
    val reference: String,
    val source: ReceiptSource,
    val status: ReceiptStatus,
    @field:Schema(description = "EXPLICIT for a stated split, PRIORITY for the by-laws' order.")
    val splitBy: ReceiptSplit?,
    val settlementJournalId: UUID?,
    val recordedBy: UUID?,
    val recordedAt: OffsetDateTime,
    val reversedAt: OffsetDateTime?,
    val rowVersion: Long,
)

/** One part of a receipt; [amount] is a decimal string. */
data class ReceiptPartResponse(
    val id: UUID,
    val type: ReceiptPartType,
    val reference: String,
    val branchId: UUID,
    @field:Schema(example = "500.00")
    val amount: String,
    val journalEntryId: UUID,
    @field:Schema(description = "The journal that moved the money to another branch, if any.")
    val clearingJournalId: UUID?,
    val reversalJournalId: UUID?,
)

/** A receipt and what it paid. [toString] leaves out what the payer typed. */
data class ReceiptDetailsResponse(
    val receipt: ReceiptResponse,
    val parts: List<ReceiptPartResponse>,
    @field:Schema(description = "Shown only when one receipt is read.")
    val payerReference: String?,
) {
    override fun toString(): String = "ReceiptDetailsResponse(id=${receipt.id})"
}

/** What the slip a member takes away prints. It names them by their number only. */
data class ReceiptSlipResponse(
    val organisationName: String,
    val branchName: String,
    @field:Schema(description = "The till that took it, for cash.")
    val tillCode: String?,
    val receiptNumber: String,
    val channel: ReceiptChannel,
    val memberNumber: String?,
    @field:Schema(example = "1500.00")
    val amount: String,
    val currencyCode: String,
    val businessDate: LocalDate,
    val recordedAt: OffsetDateTime,
    val reference: String,
    val parts: List<ReceiptSlipPartResponse>,
    @field:Schema(
        description =
            "Whether the receipt was undone or its cheque bounced; the slip then proves nothing.",
    )
    val reversed: Boolean,
    @field:Schema(description = "Whether it is a cheque the bank has not answered for.")
    val uncleared: Boolean,
)

/** One line of a slip; [amount] is a decimal string. */
data class ReceiptSlipPartResponse(
    val type: ReceiptPartType,
    val reference: String,
    @field:Schema(example = "500.00")
    val amount: String,
)

/** A request to undo a receipt. */
data class ReceiptReversalResponse(
    val id: UUID,
    val receiptId: UUID,
    @field:Schema(description = "Null in the answer of a change; the reads show it.")
    val requestReason: String?,
    val status: ReceiptReversalStatus,
    val outcome: ReceiptReversalOutcome?,
    val requestedBy: UUID,
    val requestedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    @field:Schema(description = "Null in the answer of a change; the reads show it.")
    val decisionReason: String?,
    @field:Schema(description = "Whether the person who asked approved it.")
    val selfApproved: Boolean,
    val rowVersion: Long,
)

/** The stated part; validation required every field. */
internal fun ReceiptPartRequest.toPart() =
    RequestedPart(
        checkNotNull(type),
        checkNotNull(reference),
        checkNotNull(amount).toBigDecimal(),
    )

internal fun ReceiptSplitRequest.toSplit() =
    RequestedSplit(
        parts = checkNotNull(parts).map { it.toPart() },
        held = held?.toBigDecimal() ?: BigDecimal.ZERO,
    )

/** The command; validation required every field it reads. */
internal fun RecordReceiptRequest.toCommand() =
    RecordReceipt(
        settlementAccountId = checkNotNull(settlementAccountId),
        memberId = memberId,
        employerId = employerId,
        amount = checkNotNull(amount).toBigDecimal(),
        reference = checkNotNull(reference),
        valueDate = valueDate,
        payerReference = payerReference,
        split = split?.toSplit(),
    )

internal fun Receipt.toResponse() =
    ReceiptResponse(
        id = id,
        receiptNumber = number,
        channel = channel,
        branchId = branchId,
        settlementAccountId = settlementAccountId,
        tillSessionId = tillSessionId,
        memberId = memberId,
        employerId = employerId,
        parentReceiptId = parentReceiptId,
        amount = amount.inCurrency(currencyCode),
        currencyCode = currencyCode,
        businessDate = businessDate,
        valueDate = valueDate,
        reference = reference,
        source = source,
        status = status,
        splitBy = split,
        settlementJournalId = settlementJournalId,
        recordedBy = recordedBy,
        recordedAt = recordedAt.atOffset(ZoneOffset.UTC),
        reversedAt = reversedAt?.atOffset(ZoneOffset.UTC),
        rowVersion = rowVersion,
    )

private fun ReceiptPart.toResponse(currencyCode: String) =
    ReceiptPartResponse(
        id = id,
        type = type,
        reference = reference,
        branchId = branchId,
        amount = amount.inCurrency(currencyCode),
        journalEntryId = journalId,
        clearingJournalId = clearingJournalId,
        reversalJournalId = reversalJournalId,
    )

/** What recording answers with: the caller typed the payer's text, so it is not repeated. */
internal fun ReceiptWithParts.toResponse() =
    ReceiptDetailsResponse(
        receipt = receipt.toResponse(),
        parts = parts.map { it.toResponse(receipt.currencyCode) },
        payerReference = null,
    )

internal fun ReceiptDetails.toResponse() =
    ReceiptDetailsResponse(
        receipt = receipt.toResponse(),
        parts = parts.map { it.toResponse(receipt.currencyCode) },
        payerReference = payerReference,
    )

internal fun ReceiptReversal.toResponse() =
    ReceiptReversalResponse(
        id = id,
        receiptId = receiptId,
        requestReason = requestReason,
        status = status,
        outcome = outcome,
        requestedBy = requestedBy,
        requestedAt = requestedAt.atOffset(ZoneOffset.UTC),
        decidedBy = decidedBy,
        decidedAt = decidedAt?.atOffset(ZoneOffset.UTC),
        decisionReason = decisionReason,
        selfApproved = selfApproved,
        rowVersion = rowVersion,
    )

internal fun ReceiptSlip.toResponse() =
    ReceiptSlipResponse(
        organisationName = organisationName,
        branchName = branchName,
        tillCode = tillCode,
        receiptNumber = receipt.number,
        channel = receipt.channel,
        memberNumber = memberNumber,
        amount = receipt.amount.inCurrency(receipt.currencyCode),
        currencyCode = receipt.currencyCode,
        businessDate = receipt.businessDate,
        recordedAt = receipt.recordedAt.atOffset(ZoneOffset.UTC),
        reference = receipt.reference,
        parts =
            parts.filter { it.reversalJournalId == null || receipt.reversedAt != null }.map {
                ReceiptSlipPartResponse(
                    type = it.type,
                    reference = it.reference,
                    amount = it.amount.inCurrency(receipt.currencyCode),
                )
            },
        reversed = receipt.status in UNDONE,
        uncleared = receipt.status == ReceiptStatus.UNCLEARED,
    )
