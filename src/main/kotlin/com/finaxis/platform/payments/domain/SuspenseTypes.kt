package com.finaxis.platform.payments.domain

/** What became of money whose owner nobody knew (ADR 0067 M8). */
enum class SuspenseStatus {
    /** It waits. */
    OPEN,

    /** Its member was found, and it was split for them. */
    IDENTIFIED,

    /** The bank or provider sent it back. */
    REFUNDED,

    /** The receipt was a mistake: the money never came. */
    REVERSED,
}

/** What a resolution says the money is. */
enum class SuspenseResolutionKind {
    /** It is a member's. */
    IDENTIFY,

    /** It is an employer's payment for its staff (M15). */
    EMPLOYER,

    /** It went back to a payer nobody knows. */
    REFUND,
}

/** The life of a resolution. */
enum class SuspenseResolutionStatus {
    /** Waits for a second person. */
    PENDING,

    /** Approved, and carried out. */
    APPROVED,

    /** Refused by a second person. */
    REJECTED,

    /** Taken back by who asked. */
    WITHDRAWN,
}
