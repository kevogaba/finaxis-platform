package com.finaxis.platform.payments.adapter.inbound.web.dto

import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.payments.application.payout.MemberPayoutAccount
import com.finaxis.platform.payments.application.payout.NewMemberPayoutAccount
import com.finaxis.platform.payments.application.payout.Payout
import com.finaxis.platform.payments.application.payout.PayoutBatch
import com.finaxis.platform.payments.domain.MemberPayoutAccountStatus
import com.finaxis.platform.payments.domain.PayoutBatchStatus
import com.finaxis.platform.payments.domain.PayoutBeneficiary
import com.finaxis.platform.payments.domain.PayoutFailureCode
import com.finaxis.platform.payments.domain.PayoutStatus
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

private const val MAX_BATCH = 2_000

/** Where to pay a member. Personal data: [toString] shows none of it. */
data class ProposePayoutAccountRequest(
    @field:NotNull
    @field:Schema(description = "BANK or MOBILE_MONEY.")
    val channel: PayoutChannel?,
    @field:NotNull
    @field:Schema(example = "Asha Mwangi", description = "The holder, as the bank knows them.")
    val holderName: String?,
    @field:NotNull
    @field:Schema(
        example = "0110234567",
        description = "The account number, or the phone number as E.164 for mobile money.",
    )
    val account: String?,
    @field:Schema(example = "01", description = "Required for a bank, refused for mobile money.")
    val bankCode: String?,
    @field:Schema(example = "094")
    val branchCode: String?,
    @field:Schema(
        description = "Whether payouts go there unless told otherwise; true when omitted.",
    )
    val preferred: Boolean?,
) {
    override fun toString(): String = "ProposePayoutAccountRequest(channel=$channel)"
}

/** The reason of an act on a payout, a batch or an account; the service requires and bounds it. */
data class PayoutReasonRequest(
    @field:Schema(description = "1 to 500 characters.")
    val reason: String?,
)

/** Another way to pay a waiting payout. */
data class ChoosePayoutChannelRequest(
    @field:NotNull
    val channel: PayoutChannel?,
    @field:NotNull
    @field:Schema(description = "The `row_version` as read; an older one is a 409.")
    val rowVersion: Long?,
)

/** That a payout arrived. */
data class ConfirmPayoutRequest(
    @field:Schema(
        example = "FT26123ABC",
        description = "The reference of the bank or provider, 1 to 100 characters.",
    )
    val externalReference: String?,
)

/** That a payout did not arrive. */
data class FailPayoutRequest(
    @field:NotNull
    val failureCode: PayoutFailureCode?,
)

/** Which payouts to pay out of which account. */
data class PreparePayoutBatchRequest(
    @field:NotNull
    @field:Schema(description = "An approved bank account or mobile-money float.")
    val settlementAccountId: UUID?,
    @field:Size(min = 1, max = MAX_BATCH)
    @field:Schema(description = "Omit for the oldest 2,000 that can be paid.")
    val payoutIds: Set<UUID>?,
)

/** An account a member is paid on; the number is masked. */
data class PayoutAccountResponse(
    val id: UUID,
    val memberId: UUID,
    val channel: PayoutChannel,
    @field:Schema(example = "****4567")
    val accountMasked: String,
    val preferred: Boolean,
    val status: MemberPayoutAccountStatus,
    val proposedBy: UUID,
    val proposedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    @field:Schema(description = "Null in the answer of a change; the reads show it.")
    val decisionReason: String?,
    @field:Schema(description = "Whether the person who proposed it approved it.")
    val selfApproved: Boolean,
    val endedAt: OffsetDateTime?,
    val rowVersion: Long,
)

/** A proposal in full, for who decides on it. [toString] shows none of it. */
data class PayoutAccountDetailsResponse(
    val holderName: String,
    val account: String,
    val bankCode: String?,
    val branchCode: String?,
) {
    override fun toString(): String = "PayoutAccountDetailsResponse([redacted])"
}

/** Money on its way to a member; [amount] is a decimal string of [currencyCode]. */
data class PayoutResponse(
    val id: UUID,
    @field:Schema(example = "P00000042", description = "Written in the file as the reference.")
    val payoutNumber: String,
    @field:Schema(example = "shares", description = "The product that owes the money.")
    val sourceModule: String,
    val sourceReference: String,
    val sourceJournalId: UUID,
    val memberId: UUID,
    @field:Schema(description = "The nominee it is for, when the member died; else null.")
    val nomineeId: UUID?,
    @field:Schema(description = "Who the nominee is. Null in the answer of a change.")
    val nomineeName: String?,
    val branchId: UUID,
    @field:Schema(example = "1500.00")
    val amount: String,
    val currencyCode: String,
    val channel: PayoutChannel,
    @field:Schema(
        description =
            "True for savings withdrawn: in cash, a teller pays it while PENDING, within their " +
                "own limit or with a teller approval.",
    )
    val tellerDecides: Boolean,
    val status: PayoutStatus,
    val memberPayoutAccountId: UUID?,
    val payoutBatchId: UUID?,
    val settlementAccountId: UUID?,
    val tillSessionId: UUID?,
    val issueJournalId: UUID?,
    val externalReference: String?,
    val failureCode: PayoutFailureCode?,
    val requestedBy: UUID,
    val requestedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    @field:Schema(description = "Null in the answer of a change; the reads show it.")
    val decisionReason: String?,
    val rowVersion: Long,
)

/** A batch of payouts, which is one file; [totalAmount] is a decimal string. */
data class PayoutBatchResponse(
    val id: UUID,
    val settlementAccountId: UUID,
    val fileProfileId: UUID,
    val payoutCount: Int,
    @field:Schema(example = "250000.00")
    val totalAmount: String,
    val currencyCode: String,
    val status: PayoutBatchStatus,
    val proposedBy: UUID,
    val proposedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
    @field:Schema(description = "Whether the person who prepared it approved it.")
    val selfApproved: Boolean,
    val exportedAt: OffsetDateTime?,
    val rowVersion: Long,
)

/** The proposal for [memberId]; validation required every field it reads. */
internal fun ProposePayoutAccountRequest.toAccount(memberId: UUID) =
    NewMemberPayoutAccount(
        memberId = memberId,
        channel = checkNotNull(channel),
        beneficiary =
            PayoutBeneficiary(
                holderName = checkNotNull(holderName).trim(),
                account = checkNotNull(account).trim(),
                bankCode = bankCode,
                branchCode = branchCode,
            ),
        preferred = preferred ?: true,
    )

internal fun MemberPayoutAccount.toResponse() =
    PayoutAccountResponse(
        id = id,
        memberId = memberId,
        channel = channel,
        accountMasked = accountMasked,
        preferred = preferred,
        status = status,
        proposedBy = proposedBy,
        proposedAt = proposedAt.atOffset(ZoneOffset.UTC),
        decidedBy = decision?.by,
        decidedAt = decision?.at?.atOffset(ZoneOffset.UTC),
        decisionReason = decision?.reason,
        selfApproved = decision?.selfApproved == true,
        endedAt = endedAt?.atOffset(ZoneOffset.UTC),
        rowVersion = rowVersion,
    )

internal fun PayoutBeneficiary.toResponse() =
    PayoutAccountDetailsResponse(holderName, account, bankCode, branchCode)

internal fun Payout.toResponse() =
    PayoutResponse(
        id = id,
        payoutNumber = number,
        sourceModule = source.module,
        sourceReference = source.reference,
        sourceJournalId = source.journalId,
        memberId = memberId,
        nomineeId = nominee?.relatedPartyId,
        nomineeName = nominee?.fullName,
        branchId = branchId,
        amount = amount.inCurrency(currencyCode),
        currencyCode = currencyCode,
        channel = channel,
        tellerDecides = tellerDecides,
        status = status,
        memberPayoutAccountId = memberPayoutAccountId,
        payoutBatchId = batchId,
        settlementAccountId = issue?.settlementAccountId,
        tillSessionId = issue?.tillSessionId,
        issueJournalId = issue?.journalId,
        externalReference = externalReference,
        failureCode = failureCode,
        requestedBy = requestedBy,
        requestedAt = requestedAt.atOffset(ZoneOffset.UTC),
        decidedBy = decidedBy,
        decidedAt = decidedAt?.atOffset(ZoneOffset.UTC),
        decisionReason = decisionReason,
        rowVersion = rowVersion,
    )

internal fun PayoutBatch.toResponse() =
    PayoutBatchResponse(
        id = id,
        settlementAccountId = settlementAccountId,
        fileProfileId = fileProfileId,
        payoutCount = payoutCount,
        totalAmount = totalAmount.inCurrency(currencyCode),
        currencyCode = currencyCode,
        status = status,
        proposedBy = proposedBy,
        proposedAt = proposedAt.atOffset(ZoneOffset.UTC),
        decidedBy = decision?.by,
        decidedAt = decision?.at?.atOffset(ZoneOffset.UTC),
        decisionReason = decision?.reason,
        selfApproved = decision?.selfApproved == true,
        exportedAt = file?.at?.atOffset(ZoneOffset.UTC),
        rowVersion = rowVersion,
    )
