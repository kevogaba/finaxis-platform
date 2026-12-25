package com.finaxis.platform.shares.domain

/** What moved an account; `V102`'s `chk_share_movement_type`. The sign follows from the type. */
enum class ShareMovementType(
    /** Whether the member's holding grows. A [REVERSAL] takes the opposite of what it undoes. */
    val inflow: Boolean,
) {
    /** The member paid for shares. */
    CONTRIBUTION(true),

    /** Shares received from another member. */
    TRANSFER_IN(true),

    /** Shares given to another member. */
    TRANSFER_OUT(false),

    /** Shares paid back to a leaving member. */
    REFUND(false),

    /** Shares set off against the member's debt. */
    OFFSET(false),

    /** Shares set off without the member's consent. */
    SEIZURE(false),

    /** A dividend turned into shares. */
    REINVESTMENT(true),

    /** Shares held before the society used Finaxis. */
    OPENING(true),

    /** The correction of an earlier movement. */
    REVERSAL(false),
}

/** The states of a share account (ADR 0064 S22); `V102`'s `chk_share_account_status`. */
enum class ShareAccountStatus {
    /** It can move. */
    OPEN,

    /** It holds nothing and moves no more. */
    CLOSED,
}

/** Why shares are set off (ADR 0064 S5, D9); `V105`'s `chk_share_offset_kind`. */
enum class ShareOffsetKind(
    /** The movement that takes the shares. */
    val movement: ShareMovementType,
) {
    /** The member defaulted on a loan. */
    DEFAULT_SEIZURE(ShareMovementType.SEIZURE),

    /** The member is leaving and still owes. */
    EXIT_NETTING(ShareMovementType.OFFSET),
}

/**
 * The states of a request that a second person decides (ADR 0064 S19): a reversal (`V102`), a
 * transfer (`V103`) and an offset (`V105`).
 */
enum class ShareRequestStatus {
    /** Asked for, awaiting a second person. */
    PENDING,

    /** Approved, and what was asked for is done. */
    APPROVED,

    /** Refused by a second person, with a reason. */
    REJECTED,

    /** Given up by the person who asked. */
    WITHDRAWN,
}
