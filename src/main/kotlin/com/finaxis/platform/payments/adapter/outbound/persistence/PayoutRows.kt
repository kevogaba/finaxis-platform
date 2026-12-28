package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.jooq.tables.records.MemberPayoutAccountRecord
import com.finaxis.platform.jooq.tables.records.PayoutBatchRecord
import com.finaxis.platform.jooq.tables.records.PayoutInstructionRecord
import com.finaxis.platform.payments.application.payout.MemberPayoutAccount
import com.finaxis.platform.payments.application.payout.Payout
import com.finaxis.platform.payments.application.payout.PayoutBatch
import com.finaxis.platform.payments.application.payout.PayoutBatchFile
import com.finaxis.platform.payments.application.payout.PayoutDecision
import com.finaxis.platform.payments.application.payout.PayoutIssue
import com.finaxis.platform.payments.application.payout.PayoutNominee
import com.finaxis.platform.payments.application.payout.PayoutOrigin
import com.finaxis.platform.payments.domain.MemberPayoutAccountStatus
import com.finaxis.platform.payments.domain.PayoutBatchStatus
import com.finaxis.platform.payments.domain.PayoutFailureCode
import com.finaxis.platform.payments.domain.PayoutStatus

/** The stored account; its envelope stays closed. */
internal fun MemberPayoutAccountRecord.toPayoutAccount() =
    MemberPayoutAccount(
        id = checkNotNull(id),
        organisationId = checkNotNull(organisationId),
        memberId = checkNotNull(memberId),
        channel = PayoutChannel.valueOf(checkNotNull(channel)),
        accountMasked = checkNotNull(accountMasked),
        preferred = checkNotNull(preferred),
        status = MemberPayoutAccountStatus.valueOf(checkNotNull(status)),
        proposedBy = checkNotNull(proposedBy),
        proposedAt = checkNotNull(proposedAt).toInstant(),
        decision =
            decidedBy?.let {
                PayoutDecision(
                    by = it,
                    at = checkNotNull(decidedAt).toInstant(),
                    reason = decisionReason,
                    selfApproved = checkNotNull(selfApproved),
                )
            },
        endedAt = endedAt?.toInstant(),
        rowVersion = checkNotNull(rowVersion),
    )

/** The stored payout; its envelope stays closed. */
internal fun PayoutInstructionRecord.toPayout() =
    Payout(
        id = checkNotNull(id),
        organisationId = checkNotNull(organisationId),
        number = checkNotNull(payoutNumber),
        source =
            PayoutOrigin(
                module = checkNotNull(sourceModule),
                reference = checkNotNull(sourceReference),
                journalId = checkNotNull(sourceJournalId),
            ),
        memberId = checkNotNull(memberId),
        nominee = memberRelatedPartyId?.let(::PayoutNominee),
        branchId = checkNotNull(branchId),
        amount = checkNotNull(amount),
        currencyCode = checkNotNull(currencyCode),
        channel = PayoutChannel.valueOf(checkNotNull(channel)),
        tellerDecides = checkNotNull(tellerDecides),
        memberPayoutAccountId = memberPayoutAccountId,
        batchId = payoutBatchId,
        issue = issueJournalId?.let { PayoutIssue(it, settlementAccountId, tillSessionId) },
        externalReference = externalReference,
        failureCode = failureCode?.let(PayoutFailureCode::valueOf),
        status = PayoutStatus.valueOf(checkNotNull(status)),
        requestedBy = checkNotNull(proposedBy),
        requestedAt = checkNotNull(proposedAt).toInstant(),
        decidedBy = decidedBy,
        decidedAt = decidedAt?.toInstant(),
        decisionReason = decisionReason,
        rowVersion = checkNotNull(rowVersion),
    )

/** The stored batch, in the [currencyCode] of its settlement account. */
internal fun PayoutBatchRecord.toPayoutBatch(currencyCode: String) =
    PayoutBatch(
        id = checkNotNull(id),
        organisationId = checkNotNull(organisationId),
        settlementAccountId = checkNotNull(settlementAccountId),
        fileProfileId = checkNotNull(fileProfileId),
        payoutCount = checkNotNull(payoutCount),
        totalAmount = checkNotNull(totalAmount),
        currencyCode = currencyCode,
        status = PayoutBatchStatus.valueOf(checkNotNull(status)),
        proposedBy = checkNotNull(proposedBy),
        proposedAt = checkNotNull(proposedAt).toInstant(),
        decision =
            decidedBy?.let {
                PayoutDecision(
                    by = it,
                    at = checkNotNull(decidedAt).toInstant(),
                    reason = decisionReason,
                    selfApproved = checkNotNull(selfApproved),
                )
            },
        file =
            storedObjectId?.let {
                PayoutBatchFile(it, checkNotNull(exportedAt).toInstant())
            },
        rowVersion = checkNotNull(rowVersion),
    )
