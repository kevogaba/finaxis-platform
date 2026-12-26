package com.finaxis.platform.shares.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.shares.application.account.ShareTransfer
import com.finaxis.platform.shares.domain.ShareRequestStatus
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Who gives how many shares to whom, and why. */
data class RequestShareTransferRequest(
    @field:NotNull
    val fromAccountId: UUID?,
    @field:NotNull
    @field:Schema(description = "A member, or an applicant who is still to be admitted.")
    val toMemberId: UUID?,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "500.00", description = "In the product's currency, positive.")
    val amount: String?,
    @field:NotBlank
    @field:Size(max = 500)
    @field:Schema(example = "The member asked in writing")
    val reason: String?,
) {
    override fun toString(): String = "RequestShareTransferRequest"
}

/** Where the committee's approval of a transfer is recorded. */
data class ApproveShareTransferRequest(
    @field:NotBlank
    @field:Size(max = 200)
    @field:Schema(example = "MC/2026/11 item 4", description = "Never a person's name.")
    val committeeMinuteReference: String?,
    @field:NotNull
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(description = "The day the committee met, not after the business date.")
    val committeeMetOn: LocalDate?,
) {
    override fun toString(): String = "ApproveShareTransferRequest"
}

/** Why a transfer is refused. */
data class RejectShareTransferRequest(
    @field:NotBlank
    @field:Size(max = 500)
    @field:Schema(example = "The committee did not agree")
    val reason: String?,
) {
    override fun toString(): String = "RejectShareTransferRequest"
}

/** A transfer and its decision. */
data class ShareTransferResponse(
    val id: UUID,
    val fromAccountId: UUID,
    val fromAccountNumber: String,
    val fromMemberId: UUID,
    @field:Schema(description = "The branch of the account the shares leave.")
    val branchId: UUID,
    val toMemberId: UUID,
    @field:Schema(description = "The account that received the shares; null until approved.")
    val toAccountId: UUID?,
    @field:Schema(example = "500.00")
    val amount: String,
    val currencyCode: String,
    @field:Schema(description = "APPROVED means that the shares have moved.")
    val status: ShareRequestStatus,
    val requestReason: String,
    val committeeMinuteReference: String?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val committeeMetOn: LocalDate?,
    val requestedBy: UUID,
    val requestedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
    @field:Schema(description = "True when the person who asked also approved.")
    val selfApproved: Boolean,
    val rowVersion: Long,
) {
    override fun toString(): String = "ShareTransferResponse(id=$id)"
}

/** What a change to a transfer answers: no typed reason, which only the reads show. */
data class ShareTransferMutationResponse(
    val id: UUID,
    val fromAccountId: UUID,
    val fromAccountNumber: String,
    val fromMemberId: UUID,
    @field:Schema(description = "The branch of the account the shares leave.")
    val branchId: UUID,
    val toMemberId: UUID,
    @field:Schema(description = "The account that received the shares; null until approved.")
    val toAccountId: UUID?,
    @field:Schema(example = "500.00")
    val amount: String,
    val currencyCode: String,
    @field:Schema(description = "APPROVED means that the shares have moved.")
    val status: ShareRequestStatus,
    val committeeMinuteReference: String?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val committeeMetOn: LocalDate?,
    val requestedBy: UUID,
    val requestedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    @field:Schema(description = "True when the person who asked also approved.")
    val selfApproved: Boolean,
    val rowVersion: Long,
) {
    override fun toString(): String = "ShareTransferMutationResponse(id=$id)"
}

/** The response of one transfer. */
internal fun ShareTransfer.toResponse() =
    ShareTransferResponse(
        id = id,
        fromAccountId = fromAccountId,
        fromAccountNumber = fromAccountNumber,
        fromMemberId = fromMemberId,
        branchId = branchId,
        toMemberId = toMemberId,
        toAccountId = toAccountId,
        amount = amount.inCurrency(currencyCode),
        currencyCode = currencyCode,
        status = status,
        requestReason = requestReason,
        committeeMinuteReference = minute?.reference,
        committeeMetOn = minute?.metOn,
        requestedBy = requestedBy,
        requestedAt = OffsetDateTime.ofInstant(requestedAt, ZoneOffset.UTC),
        decidedBy = decidedBy,
        decidedAt = decidedAt?.let { OffsetDateTime.ofInstant(it, ZoneOffset.UTC) },
        decisionReason = decisionReason,
        selfApproved = selfApproved,
        rowVersion = rowVersion,
    )

/** The response of a change, without the typed reasons. */
internal fun ShareTransfer.toMutationResponse() =
    ShareTransferMutationResponse(
        id = id,
        fromAccountId = fromAccountId,
        fromAccountNumber = fromAccountNumber,
        fromMemberId = fromMemberId,
        branchId = branchId,
        toMemberId = toMemberId,
        toAccountId = toAccountId,
        amount = amount.inCurrency(currencyCode),
        currencyCode = currencyCode,
        status = status,
        committeeMinuteReference = minute?.reference,
        committeeMetOn = minute?.metOn,
        requestedBy = requestedBy,
        requestedAt = OffsetDateTime.ofInstant(requestedAt, ZoneOffset.UTC),
        decidedBy = decidedBy,
        decidedAt = decidedAt?.let { OffsetDateTime.ofInstant(it, ZoneOffset.UTC) },
        selfApproved = selfApproved,
        rowVersion = rowVersion,
    )
