package com.finaxis.platform.payments.domain

import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.common.transitions.OutboxEvent
import java.util.UUID

/** The life of a payout (ADR 0067 M4). */
enum class PayoutStatus {
    /** Owed to the member; its channel may still change. */
    PENDING,

    /** Approved, with its batch or alone when it is cash; nothing is posted yet. */
    APPROVED,

    /** Out of the settlement account in the books. */
    ISSUED,

    /** The member has it. */
    CONFIRMED,

    /** It did not arrive; the product owes the money again. */
    FAILED,

    /** Called off before it was approved; the product owes the money again. */
    CANCELLED,
    ;

    /** Whether nothing more happens to it. */
    val isFinal: Boolean get() = this == CONFIRMED || this == FAILED || this == CANCELLED
}

/** Why a payout failed. */
enum class PayoutFailureCode {
    /** No such account or number. */
    ACCOUNT_INVALID,

    /** The holder's name is another. */
    NAME_MISMATCH,

    /** Above what the account or provider takes. */
    LIMIT_EXCEEDED,

    /** Refused by the bank or provider. */
    REJECTED,

    /** Paid and sent back. */
    RETURNED,

    /** The file was never sent. */
    NOT_SENT,

    /** Anything else. */
    OTHER,
}

/** The life of a batch of payouts, which is one file. */
enum class PayoutBatchStatus {
    /** Waits for a second person. */
    PENDING,

    /** Approved; its payouts are being posted. */
    APPROVED,

    /** Its file was made. */
    EXPORTED,

    /** Every payout in it was confirmed or failed. */
    SETTLED,

    /** Refused by a second person; its payouts wait again. */
    REJECTED,

    /** Taken back by its proposer; its payouts wait again. */
    WITHDRAWN,
}

/** The life of an account a member is paid on. */
enum class MemberPayoutAccountStatus {
    /** Waits for a second person. */
    PENDING,

    /** In use. */
    APPROVED,

    /** Refused by a second person. */
    REJECTED,

    /** Taken back by its proposer. */
    WITHDRAWN,

    /** Replaced or no longer used. */
    ENDED,
}

/** A batch was approved and its payouts wait to be posted (#572). Identifiers only. */
data class PayoutBatchApproved(
    val organisationId: UUID,
    val payoutBatchId: UUID,
) : OutboxEvent

/** What a settlement account of this kind pays through a file, or null when it pays none. */
fun SettlementAccountKind.payoutChannel(): PayoutChannel? =
    when (this) {
        SettlementAccountKind.BANK -> PayoutChannel.BANK
        SettlementAccountKind.MOBILE_MONEY_FLOAT -> PayoutChannel.MOBILE_MONEY
        SettlementAccountKind.CHEQUE_CLEARING -> null
    }

/** How a payout is numbered: `P` and its place in the tenant's own count. */
object PayoutNumbers {
    private const val DIGITS = 8

    /** The number of the [sequence]th payout. */
    fun of(sequence: Long): String = "P" + sequence.toString().padStart(DIGITS, '0')
}
