package com.finaxis.platform.deposits.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.deposits.application.leaving.DepositOffset
import com.finaxis.platform.deposits.application.leaving.DepositRefund
import com.finaxis.platform.deposits.domain.OffsetPart
import com.finaxis.platform.deposits.domain.OffsetStatus
import com.finaxis.platform.deposits.domain.RefundStatus
import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** What one person was sent when the account of a member who left closed. */
data class DepositRefundResponse(
    val id: UUID,
    val accountId: UUID,
    val accountNumber: String,
    val memberId: UUID,
    val branchId: UUID,
    val memberExitId: UUID,
    @field:Schema(description = "The nominee of a member who died; null when the member gets it.")
    val nomineeId: UUID?,
    val amount: String,
    val currencyCode: String,
    @field:Schema(description = "`OWED` when the payout never arrived and none replaced it.")
    val status: RefundStatus,
    @field:Schema(description = "How often it was sent.")
    val attempt: Int,
    val createdAt: Instant,
    val rowVersion: Long,
) {
    override fun toString(): String = "DepositRefundResponse(id=$id, status=$status)"
}

/** Why an offset is refused. */
data class RejectDepositOffsetRequest(
    @field:Schema(description = "1 to 500 characters.")
    val reason: String?,
)

/** What an act left an offset as; it repeats no typed text. */
data class DepositOffsetStateResponse(
    val id: UUID,
    val status: OffsetStatus,
    val rowVersion: Long,
)

/** A loan paid, or to be paid, from an account. */
data class DepositOffsetResponse(
    val id: UUID,
    val accountId: UUID,
    val accountNumber: String,
    val memberId: UUID,
    val branchId: UUID,
    @field:Schema(description = "The lending module's id of the loan.")
    val obligationReference: String,
    val amount: String,
    val currencyCode: String,
    @field:Schema(description = "What it paid of the loan; null until it is approved.")
    val principal: String?,
    val interest: String?,
    val fees: String?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(description = "When the member was told.")
    val noticeGivenOn: LocalDate,
    val status: OffsetStatus,
    val requestReason: String,
    val requestedBy: UUID,
    val requestedAt: Instant,
    val decidedBy: UUID?,
    val decidedAt: Instant?,
    val decisionReason: String?,
    @field:Schema(description = "The person who asked approved it too.")
    val selfApproved: Boolean,
    val rowVersion: Long,
) {
    override fun toString(): String = "DepositOffsetResponse(id=$id, status=$status)"
}

/** The API form of a refund. */
fun DepositRefund.toResponse() =
    DepositRefundResponse(
        id = id,
        accountId = depositAccountId,
        accountNumber = accountNumber,
        memberId = memberId,
        branchId = branchId,
        memberExitId = memberExitId,
        nomineeId = nomineeId,
        amount = amount.inCurrency(currencyCode),
        currencyCode = currencyCode,
        status = status,
        attempt = attempt,
        createdAt = createdAt,
        rowVersion = rowVersion,
    )

/** The state an act left an offset in. */
fun DepositOffset.toStateResponse() = DepositOffsetStateResponse(id, status, rowVersion)

/** The API form of an offset. */
fun DepositOffset.toResponse() =
    DepositOffsetResponse(
        id = id,
        accountId = depositAccountId,
        accountNumber = accountNumber,
        memberId = memberId,
        branchId = branchId,
        obligationReference = obligationReference,
        amount = amount.inCurrency(currencyCode),
        currencyCode = currencyCode,
        principal = parts[OffsetPart.PRINCIPAL]?.inCurrency(currencyCode),
        interest = parts[OffsetPart.INTEREST]?.inCurrency(currencyCode),
        fees = parts[OffsetPart.FEES]?.inCurrency(currencyCode),
        noticeGivenOn = noticeGivenOn,
        status = status,
        requestReason = requestReason,
        requestedBy = requestedBy,
        requestedAt = requestedAt,
        decidedBy = decision?.by,
        decidedAt = decision?.at,
        decisionReason = decision?.reason,
        selfApproved = decision?.selfApproved ?: false,
        rowVersion = rowVersion,
    )
