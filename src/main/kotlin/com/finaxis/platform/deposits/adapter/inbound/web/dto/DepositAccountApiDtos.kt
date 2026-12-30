package com.finaxis.platform.deposits.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositAccountAct
import com.finaxis.platform.deposits.application.account.DepositAccountRequest
import com.finaxis.platform.deposits.application.account.DepositHold
import com.finaxis.platform.deposits.application.account.DepositMovement
import com.finaxis.platform.deposits.application.account.LegalOrder
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.DepositHoldKind
import com.finaxis.platform.deposits.domain.DepositHoldStatus
import com.finaxis.platform.deposits.domain.DepositMovementType
import com.finaxis.platform.deposits.domain.DepositRequestKind
import com.finaxis.platform.deposits.domain.DepositRequestStatus
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** What an act on an account answers: none of what was typed about it. */
data class DepositAccountMutationResponse(
    val id: UUID,
    val accountNumber: String,
    val memberId: UUID,
    val status: DepositAccountStatus,
    val rowVersion: Long,
)

/** The answer to an act on this account. */
internal fun DepositAccount.toMutationResponse() =
    DepositAccountMutationResponse(id, accountNumber, memberId, status, rowVersion)

/** One movement of an account; [amount] is signed and a string of [currencyCode]. */
data class DepositMovementResponse(
    val id: UUID,
    val movementType: DepositMovementType,
    @field:Schema(example = "1500.00", description = "Negative when it left the account.")
    val amount: String,
    val currencyCode: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val valueDate: LocalDate,
    val sourceReference: String,
    val journalEntryId: UUID,
    val reversesMovementId: UUID?,
    val reversedByMovementId: UUID?,
    val createdAt: OffsetDateTime,
    val createdBy: UUID?,
)

/** The response of one movement of an account in [currencyCode]. */
internal fun DepositMovement.toResponse(currencyCode: String) =
    DepositMovementResponse(
        id = id,
        movementType = type,
        amount = amount.inCurrency(currencyCode),
        currencyCode = currencyCode,
        valueDate = valueDate,
        sourceReference = sourceReference,
        journalEntryId = journalEntryId,
        reversesMovementId = reversesMovementId,
        reversedByMovementId = reversedByMovementId,
        createdAt = createdAt.atUtc(),
        createdBy = createdBy,
    )

/** An act on an account that a second person approves. */
data class RequestDepositAccountActRequest(
    @field:NotNull
    @field:Schema(
        description =
            "FREEZE stops money leaving the account and UNFREEZE releases it. PLACE_HOLD keeps " +
                "an amount in it under a legal order and RELEASE_HOLD ends that. END_TERM " +
                "ends the running term of a fixed or call deposit early. The other kinds are " +
                "not possible yet.",
    )
    val kind: DepositRequestKind?,
    @field:Valid
    @field:Schema(description = "Exactly for PLACE_HOLD.")
    val legalOrder: LegalOrderRequest?,
    @field:Schema(description = "Exactly for RELEASE_HOLD: the legal hold to end.")
    val depositHoldId: UUID?,
    @field:Schema(description = "Why: 1 to 500 characters.")
    val reason: String?,
) {
    internal fun toAct() =
        DepositAccountAct(checkNotNull(kind), legalOrder?.toOrder(), depositHoldId)

    override fun toString(): String = "RequestDepositAccountActRequest(kind=$kind)"
}

/** A legal order to hold money of an account; it may name more than the account has. */
data class LegalOrderRequest(
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "50000.00")
    val amount: String?,
    @field:NotNull
    @field:Schema(description = "The order's own reference: 1 to 200 characters.")
    val reference: String?,
) {
    internal fun toOrder() =
        LegalOrder(checkNotNull(amount).toBigDecimal(), checkNotNull(reference))

    override fun toString(): String = "LegalOrderRequest(redacted)"
}

/** Money of an account that may not leave it; [amount] is a string of [currencyCode]. */
data class DepositHoldResponse(
    val id: UUID,
    val kind: DepositHoldKind,
    @field:Schema(example = "50000.00")
    val amount: String,
    val currencyCode: String,
    @field:Schema(description = "What it answers for: a loan, a guarantee or a legal order.")
    val obligationReference: String,
    val status: DepositHoldStatus,
    val createdAt: OffsetDateTime,
    val createdBy: UUID?,
    val endedAt: OffsetDateTime?,
    val endedBy: UUID?,
)

/** The response of one hold of an account in [currencyCode]. */
internal fun DepositHold.toResponse(currencyCode: String) =
    DepositHoldResponse(
        id = id,
        kind = kind,
        amount = amount.inCurrency(currencyCode),
        currencyCode = currencyCode,
        obligationReference = obligationReference,
        status = status,
        createdAt = createdAt.atUtc(),
        createdBy = createdBy,
        endedAt = endedAt?.atUtc(),
        endedBy = endedBy,
    )

/** The reason of a rejection; the service requires and bounds it. */
data class DepositRequestReasonRequest(
    @field:Schema(description = "Why the request is rejected: 1 to 500 characters.")
    val reason: String?,
)

/** A request about an account and its decision. */
data class DepositAccountRequestResponse(
    val id: UUID,
    val depositAccountId: UUID,
    val accountNumber: String,
    val memberId: UUID,
    val branchId: UUID,
    val kind: DepositRequestKind,
    @field:Schema(example = "50000.00", description = "What a legal order holds.")
    val holdAmount: String?,
    val currencyCode: String,
    @field:Schema(description = "The legal order's own reference.")
    val holdReference: String?,
    @field:Schema(description = "The legal hold it placed or asks to end.")
    val depositHoldId: UUID?,
    val status: DepositRequestStatus,
    val requestReason: String,
    val requestedBy: UUID,
    val requestedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
    @field:Schema(description = "Whether the person who asked also approved.")
    val selfApproved: Boolean,
    val rowVersion: Long,
)

/** The response of one request. */
internal fun DepositAccountRequest.toResponse() =
    DepositAccountRequestResponse(
        id = id,
        depositAccountId = depositAccountId,
        accountNumber = accountNumber,
        memberId = memberId,
        branchId = branchId,
        kind = kind,
        holdAmount = act.order?.amount?.inCurrency(currencyCode),
        currencyCode = currencyCode,
        holdReference = act.order?.reference,
        depositHoldId = holdId,
        status = status,
        requestReason = requestReason,
        requestedBy = requestedBy,
        requestedAt = requestedAt.atUtc(),
        decidedBy = decidedBy,
        decidedAt = decidedAt?.atUtc(),
        decisionReason = decisionReason,
        selfApproved = selfApproved,
        rowVersion = rowVersion,
    )

/** What an act on a request answers: no typed reason, which only the read shows. */
data class DepositAccountRequestMutationResponse(
    val id: UUID,
    val depositAccountId: UUID,
    val kind: DepositRequestKind,
    val status: DepositRequestStatus,
    val rowVersion: Long,
)

/** The answer to an act on this request. */
internal fun DepositAccountRequest.toMutationResponse() =
    DepositAccountRequestMutationResponse(id, depositAccountId, kind, status, rowVersion)
