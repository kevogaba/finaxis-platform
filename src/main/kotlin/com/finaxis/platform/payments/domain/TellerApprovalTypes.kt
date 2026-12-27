package com.finaxis.platform.payments.domain

/** What a teller asks to do above their own limit (ADR 0067 M11). */
enum class TellerOperation {
    /** Take cash from a member. */
    RECEIPT,

    /** Pay cash to a member. */
    PAYOUT,
}

/** The life of an approval of cash above a teller's limit. */
enum class TellerApprovalStatus {
    /** Waits for a second person. */
    PENDING,

    /** Allowed, for one act in the same session. */
    APPROVED,

    /** The act it allowed was done. */
    USED,

    /** Refused by a second person. */
    REJECTED,

    /** Taken back by who asked. */
    WITHDRAWN,

    /** The session ended first. */
    EXPIRED,
}
