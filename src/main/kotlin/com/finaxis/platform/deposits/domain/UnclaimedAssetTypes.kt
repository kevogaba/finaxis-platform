package com.finaxis.platform.deposits.domain

/** What kind of savings nobody claims; `V135`'s `chk_unclaimed_asset_case_class`. */
enum class UnclaimedAssetClass {
    /** Savings the member may take at any time. */
    SAVINGS,

    /** A fixed or call deposit that is over. */
    MATURED_TERM,

    /** A fixed deposit that renewed itself without word from its member. */
    RENEWING_TERM,
}

/** Where the law sends unclaimed savings; `V135`'s `chk_unclaimed_asset_case_destination`. */
enum class UnclaimedDestination {
    /** The authority that keeps unclaimed money, where the member then claims it. */
    AUTHORITY,

    /** The society's own reserve, which gives it back to a member who returns. */
    SOCIETY_RESERVE,
}

/** The states of a case; `V135`'s `chk_unclaimed_asset_case_status`. */
enum class UnclaimedCaseStatus {
    /** The months are over; nobody was told yet. */
    OPEN,

    /** The member or their next of kin was told, and the notice runs or is over. */
    NOTIFIED,

    /** What becomes of the money awaits a second person. */
    PENDING,

    /** The money went to the authority. */
    REMITTED,

    /** The money went to the society's reserve. */
    RESERVED,

    /** The member came back before the money left. */
    RETURNED,

    /** The member came back and got the money out of the reserve. */
    RESTORED,

    /** The member claimed the money from the authority. */
    RECLAIMED,
    ;

    /** Whether the money still waits in the account. */
    val isOpen: Boolean get() = this in WAITING

    /** The states in which an account has a case open. */
    companion object {
        /** The money still waits in the account. */
        val WAITING: Set<UnclaimedCaseStatus> = setOf(OPEN, NOTIFIED, PENDING)
    }
}
