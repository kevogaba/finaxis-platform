package com.finaxis.platform.shares.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.shares.application.account.ShareMovement
import com.finaxis.platform.shares.application.account.ShareReversal
import com.finaxis.platform.shares.application.query.ShareAccountView
import com.finaxis.platform.shares.domain.DividendPayoutRoute
import com.finaxis.platform.shares.domain.ShareAccountStatus
import com.finaxis.platform.shares.domain.ShareClass
import com.finaxis.platform.shares.domain.ShareMovementType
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

/** The ledger keeps the number for good, so it admits no words apart. */
private const val RECEIPT_NUMBER_PATTERN = "^[A-Za-z0-9][A-Za-z0-9._/-]{0,59}$"

/** A payment for shares an officer has received. */
data class RecordShareContributionRequest(
    @field:NotNull
    val memberId: UUID?,
    @field:NotNull
    val shareProductId: UUID?,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "1000.00", description = "In the product's currency, positive.")
    val amount: String?,
    @field:NotNull
    @field:Pattern(regexp = RECEIPT_NUMBER_PATTERN)
    @field:Schema(
        example = "RCT-000123",
        description =
            "The number of the receipt or bank slip, never a name: up to 60 letters, digits and " +
                "`.`, `_`, `/` or `-`. It pays into an account once.",
    )
    val receiptNumber: String?,
) {
    override fun toString(): String = "RecordShareContributionRequest"
}

/** Why a movement is reversed, or a request to reverse one is refused. */
data class ShareReversalReasonRequest(
    @field:NotBlank
    @field:Size(max = 500)
    @field:Schema(example = "Posted to the wrong member")
    val reason: String?,
) {
    override fun toString(): String = "ShareReversalReasonRequest"
}

/** One member's account of one share product. */
data class ShareAccountResponse(
    val id: UUID,
    @field:Schema(description = "The member's number and the product's code.")
    val accountNumber: String,
    val memberId: UUID,
    val shareProductId: UUID,
    val productCode: String,
    val productName: String,
    val shareClass: ShareClass,
    @field:Schema(description = "The branch it was opened in, which never changes.")
    val branchId: UUID,
    val status: ShareAccountStatus,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val openedOn: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val closedOn: LocalDate?,
    val currencyCode: String,
    @field:Schema(example = "1500.00", description = "What is paid up, a decimal string.")
    val paidAmount: String,
    @field:Schema(
        description =
            "The whole shares the paid amount buys at today's par value; null while no terms " +
                "of the product are in force.",
    )
    val fullShares: Long?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val lastMovementOn: LocalDate?,
    @field:Schema(description = "Where its dividends go; null for the by-laws' default.")
    val dividendPayoutRoute: DividendPayoutRoute?,
    val rowVersion: Long,
)

/** One movement of an account. */
data class ShareMovementResponse(
    val id: UUID,
    val shareAccountId: UUID,
    val movementType: ShareMovementType,
    @field:Schema(example = "500.00", description = "Signed: negative when shares leave.")
    val amount: String,
    val currencyCode: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val valueDate: LocalDate,
    val sourceReference: String,
    val journalEntryId: UUID,
    val reversesMovementId: UUID?,
    val reversedByMovementId: UUID?,
    val reason: String?,
    val createdAt: OffsetDateTime,
    val createdBy: UUID?,
) {
    override fun toString(): String = "ShareMovementResponse(id=$id)"
}

/** A request to reverse a movement and its decision. */
data class ShareReversalResponse(
    val id: UUID,
    val shareMovementId: UUID,
    val shareAccountId: UUID,
    val accountNumber: String,
    val memberId: UUID,
    val branchId: UUID,
    @field:Schema(description = "APPROVED means that the movement is reversed.")
    val status: ShareRequestStatus,
    val requestReason: String,
    val proposedBy: UUID,
    val proposedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
    @field:Schema(description = "True when the person who asked also approved.")
    val selfApproved: Boolean,
    val rowVersion: Long,
) {
    override fun toString(): String = "ShareReversalResponse(id=$id)"
}

/** What a change to a reversal answers: no typed reason, which only the reads show. */
data class ShareReversalMutationResponse(
    val id: UUID,
    val shareMovementId: UUID,
    val shareAccountId: UUID,
    val accountNumber: String,
    val memberId: UUID,
    val branchId: UUID,
    @field:Schema(description = "APPROVED means that the movement is reversed.")
    val status: ShareRequestStatus,
    val proposedBy: UUID,
    val proposedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    @field:Schema(description = "True when the person who asked also approved.")
    val selfApproved: Boolean,
    val rowVersion: Long,
) {
    override fun toString(): String = "ShareReversalMutationResponse(id=$id)"
}

/** The response of one account. */
internal fun ShareAccountView.toResponse() =
    ShareAccountResponse(
        id = account.id,
        accountNumber = account.accountNumber,
        memberId = account.memberId,
        shareProductId = account.shareProductId,
        productCode = account.productCode,
        productName = account.productName,
        shareClass = account.shareClass,
        branchId = account.branchId,
        status = account.status,
        openedOn = account.openedOn,
        closedOn = account.closedOn,
        currencyCode = account.currencyCode,
        paidAmount = account.paidAmount.inCurrency(account.currencyCode),
        fullShares = fullShares,
        lastMovementOn = account.lastMovementOn,
        dividendPayoutRoute = account.dividendPayoutRoute,
        rowVersion = account.rowVersion,
    )

/** The response of one movement of an account in [currencyCode]. */
internal fun ShareMovement.toResponse(currencyCode: String) =
    ShareMovementResponse(
        id = id,
        shareAccountId = shareAccountId,
        movementType = type,
        amount = amount.inCurrency(currencyCode),
        currencyCode = currencyCode,
        valueDate = valueDate,
        sourceReference = sourceReference,
        journalEntryId = journalEntryId,
        reversesMovementId = reversesMovementId,
        reversedByMovementId = reversedByMovementId,
        reason = reason,
        createdAt = OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC),
        createdBy = createdBy,
    )

/** The response of one reversal. */
internal fun ShareReversal.toResponse() =
    ShareReversalResponse(
        id = id,
        shareMovementId = shareMovementId,
        shareAccountId = shareAccountId,
        accountNumber = accountNumber,
        memberId = memberId,
        branchId = branchId,
        status = status,
        requestReason = requestReason,
        proposedBy = proposedBy,
        proposedAt = OffsetDateTime.ofInstant(proposedAt, ZoneOffset.UTC),
        decidedBy = decidedBy,
        decidedAt = decidedAt?.let { OffsetDateTime.ofInstant(it, ZoneOffset.UTC) },
        decisionReason = decisionReason,
        selfApproved = selfApproved,
        rowVersion = rowVersion,
    )

/** The response of a change, without the typed reasons. */
internal fun ShareReversal.toMutationResponse() =
    ShareReversalMutationResponse(
        id = id,
        shareMovementId = shareMovementId,
        shareAccountId = shareAccountId,
        accountNumber = accountNumber,
        memberId = memberId,
        branchId = branchId,
        status = status,
        proposedBy = proposedBy,
        proposedAt = OffsetDateTime.ofInstant(proposedAt, ZoneOffset.UTC),
        decidedBy = decidedBy,
        decidedAt = decidedAt?.let { OffsetDateTime.ofInstant(it, ZoneOffset.UTC) },
        selfApproved = selfApproved,
        rowVersion = rowVersion,
    )

/** Where an account's dividends go from now on. */
data class DividendPayoutRouteRequest(
    @field:Schema(description = "The route, or null for the by-laws' default.", nullable = true)
    val route: DividendPayoutRoute? = null,
)

/** Where an account's dividends go, null for the by-laws' default. */
data class DividendPayoutRouteResponse(
    val shareAccountId: UUID,
    val route: DividendPayoutRoute?,
)
