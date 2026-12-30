package com.finaxis.platform.shares

/** Where a member's dividend goes; `V102`'s `chk_share_account_payout_route`. */
enum class DividendPayoutRoute {
    /** Into the member's savings. */
    SAVINGS,

    /** Paid in cash or to a bank. */
    CASH,

    /** Into more shares of the account that earned it. */
    REINVEST,

    /** Kept as what the society owes the member. */
    PAYABLE,
}
