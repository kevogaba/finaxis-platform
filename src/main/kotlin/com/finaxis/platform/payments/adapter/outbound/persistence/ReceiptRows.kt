package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.ReceiptAllocationRecord
import com.finaxis.platform.jooq.tables.records.ReceiptRecord
import com.finaxis.platform.jooq.tables.records.ReceiptReversalRecord
import com.finaxis.platform.payments.application.receipt.Receipt
import com.finaxis.platform.payments.application.receipt.ReceiptPart
import com.finaxis.platform.payments.application.receipt.ReceiptReversal
import com.finaxis.platform.payments.domain.ReceiptChannel
import com.finaxis.platform.payments.domain.ReceiptPartType
import com.finaxis.platform.payments.domain.ReceiptReversalOutcome
import com.finaxis.platform.payments.domain.ReceiptReversalStatus
import com.finaxis.platform.payments.domain.ReceiptSource
import com.finaxis.platform.payments.domain.ReceiptSplit
import com.finaxis.platform.payments.domain.ReceiptStatus

/** The stored receipt; its envelope stays closed. */
internal fun ReceiptRecord.toReceipt() =
    Receipt(
        id = checkNotNull(id),
        organisationId = checkNotNull(organisationId),
        number = checkNotNull(receiptNumber),
        channel = ReceiptChannel.valueOf(checkNotNull(channel)),
        branchId = checkNotNull(branchId),
        settlementAccountId = settlementAccountId,
        tillSessionId = tillSessionId,
        memberId = memberId,
        employerId = employerId,
        parentReceiptId = parentReceiptId,
        amount = checkNotNull(amount),
        currencyCode = checkNotNull(currencyCode),
        businessDate = checkNotNull(businessDate),
        valueDate = checkNotNull(valueDate),
        reference = checkNotNull(externalReference),
        source = ReceiptSource.valueOf(checkNotNull(source)),
        status = ReceiptStatus.valueOf(checkNotNull(status)),
        split = splitBy?.let(ReceiptSplit::valueOf),
        settlementJournalId = settlementJournalId,
        recordedBy = createdBy,
        recordedAt = checkNotNull(createdAt).toInstant(),
        reversedAt = reversedAt?.toInstant(),
        rowVersion = checkNotNull(rowVersion),
    )

/** One part of a receipt. */
internal fun ReceiptAllocationRecord.toPart() =
    ReceiptPart(
        id = checkNotNull(id),
        receiptId = checkNotNull(receiptId),
        sequence = checkNotNull(sequence),
        type = ReceiptPartType.valueOf(checkNotNull(obligationType)),
        reference = checkNotNull(obligationReference),
        branchId = checkNotNull(branchId),
        amount = checkNotNull(amount),
        journalId = checkNotNull(journalEntryId),
        clearingJournalId = clearingJournalId,
        reversalJournalId = reversalJournalId,
    )

/** One request to undo a receipt. */
internal fun ReceiptReversalRecord.toReversal() =
    ReceiptReversal(
        id = checkNotNull(id),
        organisationId = checkNotNull(organisationId),
        receiptId = checkNotNull(receiptId),
        requestReason = checkNotNull(requestReason),
        status = ReceiptReversalStatus.valueOf(checkNotNull(status)),
        outcome = outcome?.let(ReceiptReversalOutcome::valueOf),
        requestedBy = checkNotNull(proposedBy),
        requestedAt = checkNotNull(proposedAt).toInstant(),
        decidedBy = decidedBy,
        decidedAt = decidedAt?.toInstant(),
        decisionReason = decisionReason,
        selfApproved = checkNotNull(selfApproved),
        rowVersion = checkNotNull(rowVersion),
    )
