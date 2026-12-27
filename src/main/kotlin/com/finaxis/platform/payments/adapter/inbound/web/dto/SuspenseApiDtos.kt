package com.finaxis.platform.payments.adapter.inbound.web.dto

import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.payments.application.suspense.SuspenseClaim
import com.finaxis.platform.payments.application.suspense.SuspenseDetails
import com.finaxis.platform.payments.application.suspense.SuspenseItem
import com.finaxis.platform.payments.application.suspense.SuspenseResolution
import com.finaxis.platform.payments.domain.SuspenseResolutionKind
import com.finaxis.platform.payments.domain.SuspenseResolutionStatus
import com.finaxis.platform.payments.domain.SuspenseStatus
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** What somebody says unidentified money is. [toString] leaves the reason out. */
data class ResolveSuspenseRequest(
    @field:NotNull
    @field:Schema(
        description = "IDENTIFY for a member's money, EMPLOYER for an employer's, or REFUND.",
    )
    val kind: SuspenseResolutionKind?,
    @field:Schema(description = "Whose money it is; with IDENTIFY, and only with it.")
    val memberId: UUID?,
    @field:Schema(description = "Which employer paid it; with EMPLOYER, and only with it.")
    val employerId: UUID?,
    @field:Size(max = MAX_PARTS)
    @field:Schema(
        description =
            "With IDENTIFY: what the money pays; the rest is held for the member. Omit to " +
                "follow the order in the by-laws.",
    )
    val parts: List<@Valid ReceiptPartRequest>?,
    @field:Schema(
        example = "RVS7XPL2QW",
        description =
            "With REFUND, and only with it: the bank's or provider's reference of the money " +
                "sent back, 1 to 100 characters.",
    )
    val refundReference: String?,
    @field:Schema(description = "How this is known, 1 to 500 characters.")
    val reason: String?,
) {
    override fun toString(): String = "ResolveSuspenseRequest(kind=$kind)"
}

/** Money whose owner is not known; [amount] is a decimal string of [currencyCode]. */
data class SuspenseItemResponse(
    val id: UUID,
    @field:Schema(description = "The receipt that brought the money.")
    val receiptId: UUID,
    val branchId: UUID,
    @field:Schema(example = "1500.00")
    val amount: String,
    val currencyCode: String,
    @field:Schema(description = "REVERSED when the receipt itself was undone.")
    val status: SuspenseStatus,
    val openedOn: LocalDate,
    @field:Schema(description = "The last day to settle it, where the regulatory pack gives one.")
    val resolveBy: LocalDate?,
    @field:Schema(description = "It is escalated on the first day after this one.")
    val escalateOn: LocalDate?,
    @field:Schema(description = "The business day it was escalated.")
    val escalatedOn: LocalDate?,
    val closedOn: LocalDate?,
    @field:Schema(description = "The journal that put the money in suspense.")
    val openingJournalId: UUID,
    @field:Schema(description = "The journal that took it out.")
    val releaseJournalId: UUID?,
    val rowVersion: Long,
)

/** One stated part of a resolution; [amount] is a decimal string. */
data class SuspensePartResponse(
    val type: ObligationType,
    val reference: String,
    @field:Schema(example = "500.00")
    val amount: String,
)

/** What somebody said of an item and what was decided. [toString] leaves the reasons out. */
data class SuspenseResolutionResponse(
    val id: UUID,
    val suspenseItemId: UUID,
    val kind: SuspenseResolutionKind,
    val memberId: UUID?,
    val employerId: UUID?,
    val parts: List<SuspensePartResponse>?,
    val refundReference: String?,
    @field:Schema(description = "Null in the answer of a change; the reads show it.")
    val requestReason: String?,
    val status: SuspenseResolutionStatus,
    val requestedBy: UUID,
    val requestedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    @field:Schema(description = "Null in the answer of a change; the reads show it.")
    val decisionReason: String?,
    @field:Schema(description = "Whether the person who asked approved it.")
    val selfApproved: Boolean,
    val rowVersion: Long,
) {
    override fun toString(): String = "SuspenseResolutionResponse(id=$id, status=$status)"
}

/** An item with everything that was said of it, latest first. */
data class SuspenseItemDetailsResponse(
    val item: SuspenseItemResponse,
    val resolutions: List<SuspenseResolutionResponse>,
)

/** The claim; the service requires what its kind needs and bounds the texts. */
internal fun ResolveSuspenseRequest.toClaim() =
    SuspenseClaim(
        kind = checkNotNull(kind),
        memberId = memberId,
        employerId = employerId,
        split = parts?.map { it.toPart() },
        refundReference = refundReference,
        reason = reason.orEmpty(),
    )

internal fun SuspenseItem.toResponse() =
    SuspenseItemResponse(
        id = id,
        receiptId = receiptId,
        branchId = branchId,
        amount = amount.inCurrency(currencyCode),
        currencyCode = currencyCode,
        status = status,
        openedOn = openedOn,
        resolveBy = resolveBy,
        escalateOn = escalateOn,
        escalatedOn = escalatedOn,
        closedOn = closedOn,
        openingJournalId = openingJournalId,
        releaseJournalId = releaseJournalId,
        rowVersion = rowVersion,
    )

internal fun SuspenseResolution.toResponse() =
    SuspenseResolutionResponse(
        id = id,
        suspenseItemId = itemId,
        kind = claim.kind,
        memberId = claim.memberId,
        employerId = claim.employerId,
        parts =
            claim.split?.map {
                SuspensePartResponse(it.type, it.reference, it.amount.toPlainString())
            },
        refundReference = claim.refundReference,
        requestReason = claim.reason,
        status = status,
        requestedBy = requestedBy,
        requestedAt = requestedAt.atOffset(ZoneOffset.UTC),
        decidedBy = decidedBy,
        decidedAt = decidedAt?.atOffset(ZoneOffset.UTC),
        decisionReason = decisionReason,
        selfApproved = selfApproved,
        rowVersion = rowVersion,
    )

internal fun SuspenseDetails.toResponse() =
    SuspenseItemDetailsResponse(
        item = item.toResponse(),
        resolutions = resolutions.map { it.toResponse() },
    )
