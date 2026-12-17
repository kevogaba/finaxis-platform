package com.finaxis.platform.accounting.domain

/**
 * What a watched GL account is (`V56`, #449): an account whose balance should stay near zero.
 * A tag on `gl_account.balance_watch`, not a designation, because a tenant has several of each.
 */
enum class BalanceWatchKind {
    /** Holds what could not yet be classified. */
    SUSPENSE,

    /** Holds what is in flight between two systems or two accounts. */
    CLEARING,
}

/**
 * Where a balance-watch threshold stands (#449): the rate lifecycle of `V53`, a person proposes and
 * a second approves, and an approved one is replaced by an approved successor.
 */
enum class BalanceWatchThresholdStatus {
    /** Awaiting a decision; at most one per tenant and kind. */
    PENDING,

    /** Approved by a second person; the threshold in force for its kind. */
    APPROVED,

    /** Refused by a second person, with a reason. */
    REJECTED,

    /** Taken back by its proposer. */
    WITHDRAWN,

    /** Approved once, then replaced by an approved successor for the same kind. */
    SUPERSEDED,
}
