package com.finaxis.platform.lifecycle.domain

/** The state of a request to turn a maker-checker switch off (ADR 0066). */
enum class MakerCheckerSwitchRequestStatus {
    /** Waiting for a second person. */
    PENDING,

    /** Approved, which turned the switch off. */
    APPROVED,

    /** Refused by a second person. */
    REJECTED,

    /** Taken back by its requester. */
    WITHDRAWN,
}
