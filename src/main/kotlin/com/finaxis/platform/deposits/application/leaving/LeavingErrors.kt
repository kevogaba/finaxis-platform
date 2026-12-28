package com.finaxis.platform.deposits.application.leaving

/** Stable error codes of refunds and offsets. */
object LeavingErrors {
    /** The refund is not one that is owed. */
    const val REFUND_NOT_OWED = "deposits.refund_not_owed"

    /** The nominees do not share out the whole. */
    const val NOMINEES_INCOMPLETE = "deposits.nominees_incomplete"

    /** No interim rate is approved for a member who leaves. */
    const val INTERIM_RATE_MISSING = "deposits.interim_rate_missing"

    /** The loan, the amount or the notice of an offset is not stated as it must be. */
    const val OFFSET_INVALID = "deposits.offset_invalid"

    /** The offset is not pending. */
    const val OFFSET_NOT_PENDING = "deposits.offset_not_pending"

    /** One for the same loan waits already. */
    const val OFFSET_WAITING = "deposits.offset_already_requested"

    /** The person who asked for the offset may not decide on it. */
    const val OFFSET_SELF_DECISION = "deposits.offset_self_decision"

    /** Only the person who asked may withdraw the offset. */
    const val OFFSET_NOT_REQUESTER = "deposits.offset_not_requester"

    /** The member's notice has not run out. */
    const val OFFSET_NOTICE_RUNNING = "deposits.offset_notice_running"

    /** The account is frozen or closed. */
    const val OFFSET_ACCOUNT_NOT_READY = "deposits.offset_account_not_ready"
}
