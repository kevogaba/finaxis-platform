package com.finaxis.platform.deposits.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.deposits.application.unclaimed.UnclaimedCase
import com.finaxis.platform.deposits.domain.UnclaimedAssetClass
import com.finaxis.platform.deposits.domain.UnclaimedCaseStatus
import com.finaxis.platform.deposits.domain.UnclaimedDestination
import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** Who was told, and when; one left out keeps the day it has. */
data class UnclaimedNoticeRequest(
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val memberToldOn: LocalDate? = null,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(
        example = DATE_EXAMPLE,
        type = "string",
        description = "The next of kin, when the member cannot be reached.",
    )
    val kinToldOn: LocalDate? = null,
)

/** Why a proposal is sent back. */
data class UnclaimedReasonRequest(
    @field:Schema(description = "1 to 500 characters.")
    val reason: String?,
)

/** The member's claim with the authority. */
data class UnclaimedReclaimRequest(
    @field:Schema(description = "The authority's own reference, 1 to 200 characters.")
    val externalReference: String?,
)

/** What an act left a case as; it repeats no typed text. */
data class UnclaimedCaseStateResponse(
    val id: UUID,
    val status: UnclaimedCaseStatus,
    val rowVersion: Long,
)

/** A case of unclaimed savings. */
data class UnclaimedCaseResponse(
    val id: UUID,
    val savingsAccountId: UUID,
    val accountNumber: String,
    val memberId: UUID,
    val branchId: UUID,
    val assetClass: UnclaimedAssetClass,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(
        example = DATE_EXAMPLE,
        type = "string",
        description = "The day the months without the member's use were over.",
    )
    val presumedOn: LocalDate,
    val destination: UnclaimedDestination,
    val noticeDays: Int,
    val needsGeneralMeeting: Boolean,
    val status: UnclaimedCaseStatus,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val memberToldOn: LocalDate?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val kinToldOn: LocalDate?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(
        example = DATE_EXAMPLE,
        type = "string",
        description = "The last day of the notice; the end is proposed after it.",
    )
    val noticeEndsOn: LocalDate?,
    val hasMeetingMinute: Boolean,
    val proposedBy: UUID?,
    val proposedAt: Instant?,
    val returnReason: String?,
    val decidedBy: UUID?,
    val decidedAt: Instant?,
    val selfApproved: Boolean,
    @field:Schema(example = "1500.00", description = "What left the account, once approved.")
    val amount: String?,
    val movementId: UUID?,
    val restoredMovementId: UUID?,
    val externalReference: String?,
    val rowVersion: Long,
)

/** What an act left the case as. */
internal fun UnclaimedCase.toStateResponse() = UnclaimedCaseStateResponse(id, status, rowVersion)

/** The response of one case. */
internal fun UnclaimedCase.toResponse() =
    UnclaimedCaseResponse(
        id = id,
        savingsAccountId = depositAccountId,
        accountNumber = accountNumber,
        memberId = memberId,
        branchId = branchId,
        assetClass = assetClass,
        presumedOn = presumedOn,
        destination = rule.destination,
        noticeDays = rule.noticeDays,
        needsGeneralMeeting = rule.needsGeneralMeeting,
        status = status,
        memberToldOn = notice?.memberToldOn,
        kinToldOn = notice?.kinToldOn,
        noticeEndsOn = notice?.endsOn,
        hasMeetingMinute = meetingDocumentId != null,
        proposedBy = proposedBy,
        proposedAt = proposedAt,
        returnReason = returnReason,
        decidedBy = settlement?.decidedBy,
        decidedAt = settlement?.decidedAt,
        selfApproved = settlement?.selfApproved ?: false,
        amount = settlement?.amount?.inCurrency(currencyCode),
        movementId = settlement?.movementId,
        restoredMovementId = restoredMovementId,
        externalReference = externalReference,
        rowVersion = rowVersion,
    )
