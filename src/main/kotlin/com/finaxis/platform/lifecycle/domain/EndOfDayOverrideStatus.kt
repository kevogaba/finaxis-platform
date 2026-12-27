package com.finaxis.platform.lifecycle.domain

/** The state of a request to end a business day whose checks fail (#582, ADR 0067 M14). */
enum class EndOfDayOverrideStatus {
    /** Waiting for a second person. */
    PENDING,

    /** Authorised, and not used yet. */
    APPROVED,

    /** The day ended under it. */
    USED,

    /** Refused by a second person. */
    REJECTED,

    /** Taken back by the person who asked. */
    WITHDRAWN,
}
