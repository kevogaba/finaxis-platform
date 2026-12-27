package com.finaxis.platform.payments.domain

/** The permission codes of the payments module (`V113` on). */
object PaymentPermissions {
    /** Read settlement accounts and file profiles. */
    const val SETTLEMENT_VIEW = "settlement_account.view"

    /** Propose a settlement account, withdraw one's own, and edit an approved one's settings. */
    const val SETTLEMENT_PROPOSE = "settlement_account.propose"

    /** Approve or reject a settlement account, and close one. */
    const val SETTLEMENT_APPROVE = "settlement_account.approve"

    /** Create and retire file profiles. */
    const val PROFILE_MANAGE = "file_profile.manage"

    /** Read tills, sessions, movements and cash transfers (`V114`). */
    const val TILL_VIEW = "till.view"

    /** Create, edit and close a till or vault. */
    const val TILL_MANAGE = "till.manage"

    /** Hold a till: open, count and close one's own session, receive cash, and pay it. */
    const val SESSION_OPERATE = "till_session.operate"

    /** Reopen another person's session. */
    const val SESSION_SUPERVISE = "till_session.supervise"

    /** Ask to move cash out of one's own till, and withdraw that. */
    const val TRANSFER_REQUEST = "cash_transfer.request"

    /** Approve, reject or cancel a cash transfer. */
    const val TRANSFER_APPROVE = "cash_transfer.approve"

    /** Read imported statements and their lines (`V115`). */
    const val STATEMENT_VIEW = "statement.view"

    /** Upload the statement file of a settlement account. */
    const val STATEMENT_IMPORT = "statement.import"

    /** Read payouts, their batches and members' payout accounts, masked (`V116`). */
    const val PAYOUT_VIEW = "payout.view"

    /** Batch payouts, choose how they are paid, make the file and record what became of them. */
    const val PAYOUT_PREPARE = "payout.prepare"

    /** Approve or reject a payout batch, or cancel a payout that is in none. */
    const val PAYOUT_APPROVE = "payout.approve"

    /** Propose the account a member is paid on, and withdraw one's own proposal. */
    const val PAYOUT_ACCOUNT_PROPOSE = "member_payout_account.propose"

    /** Approve, reject or end the account a member is paid on. */
    const val PAYOUT_ACCOUNT_APPROVE = "member_payout_account.approve"

    /** Read receipts, what each paid and what is held for a member (`V117`). */
    const val RECEIPT_VIEW = "receipt.view"

    /** Record money received and apply what is held for a member. */
    const val RECEIPT_RECORD = "receipt.record"

    /** Ask for a receipt to be undone, and withdraw that. */
    const val RECEIPT_REVERSAL_REQUEST = "receipt.request_reversal"

    /** Approve or reject undoing a receipt. */
    const val RECEIPT_REVERSAL_APPROVE = "receipt.approve_reversal"

    /** Read check-off cycles and what each asks of whom (`V118`). */
    const val CHECKOFF_VIEW = "checkoff.view"

    /** Open an employer's month, ask for its deduction schedule and download the file. */
    const val CHECKOFF_PREPARE = "checkoff.prepare"

    /** Say whose unidentified money it is or that it was sent back, and withdraw that (`V119`). */
    const val SUSPENSE_RESOLVE = "suspense.resolve"

    /** Approve or reject what is said of unidentified money. */
    const val SUSPENSE_APPROVE = "suspense.approve"

    /** Approve or reject cash above a teller's own limit (`V120`). */
    const val TELLER_APPROVE = "teller_transaction.approve"

    /** Settle what a statement and the books do not agree on (`V121`). */
    const val RECONCILIATION_RESOLVE = "reconciliation_exception.resolve"

    /** Approve or reject who stays unpaid when an employer pays less than its file (`V123`). */
    const val CHECKOFF_APPROVE = "checkoff.approve"

    /** Say why something stays open when a business day ends (`V124`). */
    const val DAY_END_CARRY_FORWARD = "day_end.carry_forward"
}
