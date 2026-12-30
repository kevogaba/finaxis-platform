package com.finaxis.platform.deposits.domain

/** The states of a withdrawal of savings; `V132`'s `chk_savings_withdrawal_status`. */
enum class WithdrawalStatus {
    /** Announced; it holds no money, and is paid once its day has come. */
    NOTICE,

    /** Out of the account, with a payout on its way to the member. */
    POSTED,

    /** The payout never reached the member, and the money is in the account again. */
    RETURNED,

    /** A notice taken back unused. */
    CANCELLED,
}
