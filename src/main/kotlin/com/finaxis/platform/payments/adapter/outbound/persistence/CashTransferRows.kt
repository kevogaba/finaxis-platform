package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.CASH_TRANSFER
import com.finaxis.platform.payments.application.till.CashTransferCancellation
import com.finaxis.platform.payments.application.till.CashTransferDecision
import com.finaxis.platform.payments.application.till.CashTransferReceipt
import org.jooq.Record

/** Who decided on a `cash_transfer`, or null while it waits. */
internal fun Record.toDecision(): CashTransferDecision? =
    get(CASH_TRANSFER.DECIDED_BY)?.let {
        CashTransferDecision(
            by = it,
            at = checkNotNull(get(CASH_TRANSFER.DECIDED_AT)).toInstant(),
            reason = get(CASH_TRANSFER.DECISION_REASON),
            selfApproved = checkNotNull(get(CASH_TRANSFER.SELF_APPROVED)),
        )
    }

/** Who took a `cash_transfer` in, or null. */
internal fun Record.toArrival(): CashTransferReceipt? =
    get(CASH_TRANSFER.RECEIVED_BY)?.let {
        CashTransferReceipt(
            by = it,
            at = checkNotNull(get(CASH_TRANSFER.RECEIVED_AT)).toInstant(),
            journalEntryId = checkNotNull(get(CASH_TRANSFER.RECEIVED_JOURNAL_ID)),
        )
    }

/** Who called a `cash_transfer` off, or null. */
internal fun Record.toCancellation(): CashTransferCancellation? =
    get(CASH_TRANSFER.CANCELLED_BY)?.let {
        CashTransferCancellation(
            by = it,
            at = checkNotNull(get(CASH_TRANSFER.CANCELLED_AT)).toInstant(),
            reason = checkNotNull(get(CASH_TRANSFER.CANCEL_REASON)),
        )
    }
