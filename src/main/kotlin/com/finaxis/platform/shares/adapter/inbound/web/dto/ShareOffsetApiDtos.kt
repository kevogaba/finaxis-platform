package com.finaxis.platform.shares.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.shares.application.account.ShareOffset
import com.finaxis.platform.shares.domain.ShareOffsetKind
import com.finaxis.platform.shares.domain.ShareRequestStatus
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Why an offset is refused. */
data class RejectShareOffsetRequest(
    @field:NotBlank
    @field:Size(max = 500)
    @field:Schema(example = "The member has paid the arrears")
    val reason: String?,
) {
    override fun toString(): String = "RejectShareOffsetRequest"
}

/** An offset and its decision. */
data class ShareOffsetResponse(
    val id: UUID,
    val shareAccountId: UUID,
    val shareAccountNumber: String,
    val memberId: UUID,
    @field:Schema(description = "The branch of the share account.")
    val branchId: UUID,
    @field:Schema(description = "EXIT_NETTING at the member's exit, DEFAULT_SEIZURE on default.")
    val kind: ShareOffsetKind,
    @field:Schema(description = "The lending module's id of the loan.")
    val loanReference: String,
    @field:Schema(example = "500.00")
    val amount: String,
    val currencyCode: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(description = "When the member was told of the offset.")
    val noticeGivenOn: LocalDate,
    @field:Schema(description = "The officers who decided on the offset.")
    val approvingOfficers: List<UUID>,
    @field:Schema(description = "APPROVED means that the shares have paid the loan.")
    val status: ShareRequestStatus,
    val requestReason: String,
    val requestedBy: UUID,
    val requestedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
    @field:Schema(description = "True when the person who asked also approved.")
    val selfApproved: Boolean,
    val rowVersion: Long,
) {
    override fun toString(): String = "ShareOffsetResponse(id=$id)"
}

/** What a change to an offset answers: no typed reason, which only the reads show. */
data class ShareOffsetMutationResponse(
    val id: UUID,
    val shareAccountId: UUID,
    val shareAccountNumber: String,
    val memberId: UUID,
    @field:Schema(description = "The branch of the share account.")
    val branchId: UUID,
    @field:Schema(description = "EXIT_NETTING at the member's exit, DEFAULT_SEIZURE on default.")
    val kind: ShareOffsetKind,
    @field:Schema(description = "The lending module's id of the loan.")
    val loanReference: String,
    @field:Schema(example = "500.00")
    val amount: String,
    val currencyCode: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(description = "When the member was told of the offset.")
    val noticeGivenOn: LocalDate,
    @field:Schema(description = "The officers who decided on the offset.")
    val approvingOfficers: List<UUID>,
    @field:Schema(description = "APPROVED means that the shares have paid the loan.")
    val status: ShareRequestStatus,
    val requestedBy: UUID,
    val requestedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    @field:Schema(description = "True when the person who asked also approved.")
    val selfApproved: Boolean,
    val rowVersion: Long,
) {
    override fun toString(): String = "ShareOffsetMutationResponse(id=$id)"
}

/** The response of one offset. */
internal fun ShareOffset.toResponse() =
    ShareOffsetResponse(
        id = id,
        shareAccountId = shareAccountId,
        shareAccountNumber = accountNumber,
        memberId = memberId,
        branchId = branchId,
        kind = grounds.kind,
        loanReference = grounds.loanReference,
        amount = amount.inCurrency(currencyCode),
        currencyCode = currencyCode,
        noticeGivenOn = grounds.noticeGivenOn,
        approvingOfficers = grounds.approvingOfficers.sorted(),
        status = status,
        requestReason = grounds.reason,
        requestedBy = requestedBy,
        requestedAt = OffsetDateTime.ofInstant(requestedAt, ZoneOffset.UTC),
        decidedBy = decidedBy,
        decidedAt = decidedAt?.let { OffsetDateTime.ofInstant(it, ZoneOffset.UTC) },
        decisionReason = decisionReason,
        selfApproved = selfApproved,
        rowVersion = rowVersion,
    )

/** The response of a change, without the typed reasons. */
internal fun ShareOffset.toMutationResponse() =
    ShareOffsetMutationResponse(
        id = id,
        shareAccountId = shareAccountId,
        shareAccountNumber = accountNumber,
        memberId = memberId,
        branchId = branchId,
        kind = grounds.kind,
        loanReference = grounds.loanReference,
        amount = amount.inCurrency(currencyCode),
        currencyCode = currencyCode,
        noticeGivenOn = grounds.noticeGivenOn,
        approvingOfficers = grounds.approvingOfficers.sorted(),
        status = status,
        requestedBy = requestedBy,
        requestedAt = OffsetDateTime.ofInstant(requestedAt, ZoneOffset.UTC),
        decidedBy = decidedBy,
        decidedAt = decidedAt?.let { OffsetDateTime.ofInstant(it, ZoneOffset.UTC) },
        selfApproved = selfApproved,
        rowVersion = rowVersion,
    )
