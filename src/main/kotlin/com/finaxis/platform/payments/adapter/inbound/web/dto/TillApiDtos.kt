package com.finaxis.platform.payments.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.payments.application.till.CashTransfer
import com.finaxis.platform.payments.application.till.MyTill
import com.finaxis.platform.payments.application.till.NewCashTransfer
import com.finaxis.platform.payments.application.till.NewTill
import com.finaxis.platform.payments.application.till.Till
import com.finaxis.platform.payments.application.till.TillMovement
import com.finaxis.platform.payments.application.till.TillSession
import com.finaxis.platform.payments.domain.CashCount
import com.finaxis.platform.payments.domain.CashTransferStatus
import com.finaxis.platform.payments.domain.TillKind
import com.finaxis.platform.payments.domain.TillMovementOriginType
import com.finaxis.platform.payments.domain.TillMovementType
import com.finaxis.platform.payments.domain.TillSessionStatus
import com.finaxis.platform.payments.domain.TillStatus
import com.finaxis.platform.payments.domain.TillVarianceStatus
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

private const val MAX_DENOMINATIONS = 50

/** A till or vault to create, empty. */
data class CreateTillRequest(
    @field:NotNull
    @field:Schema(description = "The active branch it stands in.")
    val branchId: UUID?,
    @field:NotNull
    @field:Schema(example = "TILL-1", description = "Unique in the tenant; never changes.")
    val code: String?,
    @field:NotNull
    @field:Schema(example = "Front counter")
    val name: String?,
    @field:NotNull
    val kind: TillKind?,
    @field:Pattern(regexp = PAYMENT_AMOUNT_PATTERN)
    @field:Schema(example = "200000.00", description = "Required for a TILL.")
    val cashLimit: String?,
)

/** The name and limit of a till; an omitted limit is cleared, which only a vault allows. */
data class UpdateTillRequest(
    @field:NotNull
    @field:Schema(description = "The `row_version` as read; an older one is a 409.")
    val rowVersion: Long?,
    @field:NotNull
    val name: String?,
    @field:Pattern(regexp = PAYMENT_AMOUNT_PATTERN)
    @field:Schema(example = "200000.00")
    val cashLimit: String?,
)

/** How many notes or coins of one value were counted. */
data class CashCountLine(
    @field:NotNull
    @field:Pattern(regexp = PAYMENT_AMOUNT_PATTERN)
    @field:Schema(example = "1000")
    val value: String?,
    @field:NotNull
    @field:Min(1)
    @field:Schema(example = "12")
    val count: Int?,
)

/** What a till was counted as; no lines is an empty till. */
data class CountTillRequest(
    @field:NotNull
    @field:Size(max = MAX_DENOMINATIONS)
    val denominations: List<@Valid CashCountLine>?,
    @field:Schema(description = "Required when the count differs: 1 to 500 characters.")
    val varianceReason: String?,
)

/** The reason of an act on a till session or cash transfer; the service requires and bounds it. */
data class CashReasonRequest(
    @field:Schema(description = "1 to 500 characters.")
    val reason: String?,
)

/** Cash to move out of the till the caller holds. */
data class RequestCashTransferRequest(
    @field:NotNull
    val fromTillId: UUID?,
    @field:NotNull
    val toTillId: UUID?,
    @field:NotNull
    @field:Pattern(regexp = PAYMENT_AMOUNT_PATTERN)
    @field:Schema(example = "50000.00")
    val amount: String?,
    @field:Schema(description = "Optional: 1 to 500 characters.")
    val reason: String?,
)

/** What the receiver counted. */
data class ReceiveCashTransferRequest(
    @field:NotNull
    @field:Pattern(regexp = PAYMENT_AMOUNT_PATTERN)
    @field:Schema(example = "50000.00", description = "What arrived, as counted.")
    val countedAmount: String?,
)

/** A till or vault; amounts are decimal strings of [currencyCode]. */
data class TillResponse(
    val id: UUID,
    val branchId: UUID,
    val code: String,
    val name: String,
    val kind: TillKind,
    val status: TillStatus,
    val currencyCode: String,
    @field:Schema(example = "200000.00")
    val cashLimit: String?,
    @field:Schema(example = "84500.00")
    val cashBalance: String,
    @field:Schema(description = "It takes no further receipt until cash went to the vault.")
    val overLimit: Boolean,
    val rowVersion: Long,
)

/** One person's day at a till; the counted amounts are set once it is counted. */
data class TillSessionResponse(
    val id: UUID,
    val tillId: UUID,
    val tellerUserId: UUID,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val businessDate: LocalDate,
    val status: TillSessionStatus,
    val openingBalance: String,
    val openedAt: OffsetDateTime,
    val expectedClosing: String?,
    val countedClosing: String?,
    val denominations: List<CashCountLine>?,
    @field:Schema(example = "-50.00", description = "Counted less expected.")
    val variance: String?,
    val varianceStatus: TillVarianceStatus?,
    val varianceReason: String?,
    val varianceDecidedBy: UUID?,
    val varianceDecidedAt: OffsetDateTime?,
    @field:Schema(description = "Whether the person who holds the till approved it themselves.")
    val varianceSelfApproved: Boolean,
    val varianceJournalEntryId: UUID?,
    val reopenedBy: UUID?,
    val reopenedAt: OffsetDateTime?,
    val reopenReason: String?,
    val closedAt: OffsetDateTime?,
    val rowVersion: Long,
)

/** The record a movement was made for. */
data class TillMovementOriginResponse(
    val type: TillMovementOriginType,
    val id: UUID,
    @field:Schema(example = "R00000042", description = "Set for a receipt and a payout.")
    val number: String?,
    @field:Schema(description = "Set for a receipt of a known member and a payout.")
    val memberId: UUID?,
)

/** What the movements of one type add up to in a session. */
data class TillMovementTotalResponse(
    val type: TillMovementType,
    @field:Schema(example = "21")
    val count: Int,
    @field:Schema(example = "-30000.00", description = "Negative when cash left.")
    val amount: String,
)

/** The till the caller holds and their day at it; no till and session when they hold none. */
data class MyTillResponse(
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val businessDate: LocalDate?,
    @field:Schema(
        example = "[\"1000\", \"500\"]",
        description = "The notes and coins a count may name; empty when the tenant states none.",
    )
    val denominations: List<String>,
    val till: TillResponse?,
    val session: TillSessionResponse?,
    @field:Schema(description = "One entry for each type of movement the session has.")
    val totals: List<TillMovementTotalResponse>,
)

/** One change of a till's cash. */
data class TillMovementResponse(
    val id: UUID,
    val tillId: UUID,
    val sessionId: UUID,
    val type: TillMovementType,
    @field:Schema(example = "-50000.00", description = "Negative when cash left.")
    val amount: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val businessDate: LocalDate,
    val sourceReference: String,
    @field:Schema(description = "What it was made for; null for an opening or a difference.")
    val origin: TillMovementOriginResponse?,
    val journalEntryId: UUID,
    val createdBy: UUID?,
    val createdAt: OffsetDateTime,
)

/** A transfer of cash between two tills. */
data class CashTransferResponse(
    val id: UUID,
    val fromTillId: UUID,
    val toTillId: UUID,
    val amount: String,
    val currencyCode: String,
    val status: CashTransferStatus,
    val requestReason: String?,
    val requestedBy: UUID,
    val requestedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
    val selfApproved: Boolean,
    val receivedBy: UUID?,
    val receivedAt: OffsetDateTime?,
    val journalEntryId: UUID?,
    val cancelledBy: UUID?,
    val cancelledAt: OffsetDateTime?,
    val cancelReason: String?,
    val rowVersion: Long,
)

/** The till the request states. */
internal fun CreateTillRequest.toNewTill() =
    NewTill(
        branchId = checkNotNull(branchId),
        code = checkNotNull(code),
        name = checkNotNull(name),
        kind = checkNotNull(kind),
        cashLimit = cashLimit?.toBigDecimal(),
    )

/** The counts the request states. */
internal fun CountTillRequest.toCounts(): List<CashCount> =
    checkNotNull(denominations).map {
        CashCount(checkNotNull(it.value).toBigDecimal(), checkNotNull(it.count))
    }

/** The transfer the request states. */
internal fun RequestCashTransferRequest.toTransfer() =
    NewCashTransfer(
        fromTillId = checkNotNull(fromTillId),
        toTillId = checkNotNull(toTillId),
        amount = checkNotNull(amount).toBigDecimal(),
        reason = reason,
    )

/** The response of one till. */
internal fun Till.toResponse() =
    TillResponse(
        id = id,
        branchId = branchId,
        code = code,
        name = name,
        kind = kind,
        status = status,
        currencyCode = currencyCode,
        cashLimit = cashLimit?.inCurrency(currencyCode),
        cashBalance = cashBalance.inCurrency(currencyCode),
        overLimit = overLimit,
        rowVersion = rowVersion,
    )

/** The response of one session of a till in [currencyCode]. */
internal fun TillSession.toResponse(currencyCode: String): TillSessionResponse {
    val approval = count?.variance?.approval
    return TillSessionResponse(
        id = id,
        tillId = tillId,
        tellerUserId = tellerUserId,
        businessDate = businessDate,
        status = status,
        openingBalance = openingBalance.inCurrency(currencyCode),
        openedAt = openedAt.atOffset(ZoneOffset.UTC),
        expectedClosing = count?.expected?.inCurrency(currencyCode),
        countedClosing = count?.counted?.inCurrency(currencyCode),
        denominations =
            count?.denominations?.map { CashCountLine(it.value.toPlainString(), it.count) },
        variance = count?.let { (it.counted - it.expected).inCurrency(currencyCode) },
        varianceStatus = count?.variance?.status,
        varianceReason = count?.variance?.reason,
        varianceDecidedBy = approval?.by,
        varianceDecidedAt = approval?.at?.atOffset(ZoneOffset.UTC),
        varianceSelfApproved = approval?.selfApproved == true,
        varianceJournalEntryId = approval?.journalEntryId,
        reopenedBy = reopening?.by,
        reopenedAt = reopening?.at?.atOffset(ZoneOffset.UTC),
        reopenReason = reopening?.reason,
        closedAt = closedAt?.atOffset(ZoneOffset.UTC),
        rowVersion = rowVersion,
    )
}

/** The response of one movement of a till in [currencyCode]. */
internal fun TillMovement.toResponse(currencyCode: String) =
    TillMovementResponse(
        id = id,
        tillId = tillId,
        sessionId = sessionId,
        type = type,
        amount = amount.inCurrency(currencyCode),
        businessDate = businessDate,
        sourceReference = sourceReference,
        origin = origin?.run { TillMovementOriginResponse(type, id, number, memberId) },
        journalEntryId = journalEntryId,
        createdBy = createdBy,
        createdAt = createdAt.atOffset(ZoneOffset.UTC),
    )

/** The response of the caller's own till. */
internal fun MyTill.toResponse() =
    MyTillResponse(
        businessDate = businessDate,
        denominations = denominations.map { it.toPlainString() },
        till = held?.till?.toResponse(),
        session = held?.run { session.toResponse(till.currencyCode) },
        totals =
            held?.till?.currencyCode.orEmpty().let { currency ->
                totals.map {
                    TillMovementTotalResponse(it.type, it.count, it.amount.inCurrency(currency))
                }
            },
    )

/** The response of one cash transfer. */
internal fun CashTransfer.toResponse() =
    CashTransferResponse(
        id = id,
        fromTillId = fromTillId,
        toTillId = toTillId,
        amount = amount.inCurrency(currencyCode),
        currencyCode = currencyCode,
        status = status,
        requestReason = requestReason,
        requestedBy = requestedBy,
        requestedAt = requestedAt.atOffset(ZoneOffset.UTC),
        decidedBy = decision?.by,
        decidedAt = decision?.at?.atOffset(ZoneOffset.UTC),
        decisionReason = decision?.reason,
        selfApproved = decision?.selfApproved ?: false,
        receivedBy = receipt?.by,
        receivedAt = receipt?.at?.atOffset(ZoneOffset.UTC),
        journalEntryId = receipt?.journalEntryId,
        cancelledBy = cancellation?.by,
        cancelledAt = cancellation?.at?.atOffset(ZoneOffset.UTC),
        cancelReason = cancellation?.reason,
        rowVersion = rowVersion,
    )
