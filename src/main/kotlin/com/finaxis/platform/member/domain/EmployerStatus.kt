package com.finaxis.platform.member.domain

/** The states of an employer (ADR 0062 P15); `V84`'s `chk_employer_status`. */
enum class EmployerStatus {
    /** Registered, awaiting a second person. */
    PENDING_APPROVAL,

    /** Takes new employments. */
    ACTIVE,

    /** The registration was refused; its code is free again. */
    REJECTED,

    /** Takes no new employment and keeps its old ones. */
    INACTIVE,

    /** The proposer withdrew the registration; its code is free again. */
    WITHDRAWN,
}

/** What waits for the second person on an employer. */
enum class EmployerProposal {
    /** The registration itself. */
    REGISTRATION,

    /** A new name or check-off code. */
    CHANGE,

    /** `ACTIVE` to `INACTIVE`. */
    DEACTIVATION,

    /** `INACTIVE` to `ACTIVE`. */
    REACTIVATION,
}
