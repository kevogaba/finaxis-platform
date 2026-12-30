package com.finaxis.platform.deposits.domain

/** The states of one day's interest; `V130`'s `chk_interest_accrual_run_status`. */
enum class InterestRunStatus {
    /** Its accounts are being worked out. */
    RUNNING,

    /** Worked out and posted. */
    POSTED,

    /** Posted, and what the accounts have earned is to be added to them. */
    PAYMENT_DUE,

    /** Posted, and the accounts were paid. */
    PAID,
}
