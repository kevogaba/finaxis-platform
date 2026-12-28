package com.finaxis.platform.deposits.application.account

/** The stable refusal codes of deposit accounts (#588); a detail echoes no value or id. */
object DepositAccountErrors {
    /** The person is no admitted member in good standing, or is leaving (409). */
    const val MEMBER_NOT_ELIGIBLE = "deposits.member_not_eligible"

    /** The member's identity documents or review have expired (409). */
    const val KYC_EXPIRED = "deposits.member_kyc_expired"

    /** The tenant has no such product of the family (422). */
    const val PRODUCT_UNKNOWN = "deposits.product_unknown"

    /** No approved terms of the product are in force (409). */
    const val PRODUCT_NOT_IN_FORCE = "deposits.product_not_in_force"

    /** The member already has an account of the product, and may have one only (409). */
    const val ACCOUNT_EXISTS = "deposits.account_exists"

    /** What is stated about the account does not suit its product (422). */
    const val DETAILS_INVALID = "deposits.account_details_invalid"

    /** A term of the account runs, so its money stays as it is (409). */
    const val TERM_RUNNING = "deposits.term_running"

    /** The account is closed (409). */
    const val ACCOUNT_CLOSED = "deposits.account_closed"

    /** An amount that is not positive, or does not fit the currency (422). */
    const val AMOUNT_INVALID = "deposits.amount_invalid"

    /** A monthly amount starts on the first of this month or a later one (422). */
    const val PLAN_START_INVALID = "deposits.plan_start_invalid"

    /** The payment of this reference was undone; its reference never pays again (409). */
    const val CREDIT_REVERSED = "deposits.credit_reversed"

    /** The movement is already undone (409). */
    const val ALREADY_REVERSED = "deposits.movement_already_reversed"

    /** The product does not take its money out of the receipts clearing account (409). */
    const val NOT_CLEARED_BY_RECEIPTS = "deposits.not_cleared_by_receipts"

    /** A monthly amount is below the least the by-laws ask (422). */
    const val PLAN_BELOW_MINIMUM = "deposits.plan_below_minimum"

    /** Money of this family is never moved to another account (409). */
    const val TRANSFER_NOT_ALLOWED = "deposits.transfer_not_allowed"

    /** The account the money should go to is unknown, or is the one it comes from (422). */
    const val DESTINATION_INVALID = "deposits.destination_invalid"

    /** The market does not let savings move to another member (409). */
    const val MEMBER_TRANSFER_NOT_ALLOWED = "deposits.member_transfer_not_allowed"

    /** Too few of the member's signatories signed, or someone who is none (422). */
    const val SIGNATORIES_INSUFFICIENT = "deposits.signatories_insufficient"

    /** The member may not take money out as they stand (409). */
    const val MEMBER_RESTRICTED = "deposits.member_restricted"

    /** The account is frozen, dormant or closed, so nothing leaves it (409). */
    const val ACCOUNT_NOT_OPEN = "deposits.account_not_open"

    /** A term deposit, or a holiday account outside its months, pays nothing out (409). */
    const val NOT_WITHDRAWABLE_NOW = "deposits.not_withdrawable_now"

    /** The account does not hold that much above what it must keep (409). */
    const val BALANCE_INSUFFICIENT = "deposits.balance_insufficient"

    /** Nothing is paid out of this family before the member leaves (409). */
    const val WITHDRAWAL_NOT_ALLOWED = "deposits.withdrawal_not_allowed"

    /** The product's withdrawals of the month are used up (409). */
    const val WITHDRAWAL_LIMIT_REACHED = "deposits.withdrawal_limit_reached"

    /** The by-laws ask for notice of a withdrawal this large (409). */
    const val WITHDRAWAL_NOTICE_REQUIRED = "deposits.withdrawal_notice_required"

    /** The by-laws ask for no notice of a withdrawal this small (409). */
    const val WITHDRAWAL_NOTICE_NOT_NEEDED = "deposits.withdrawal_notice_not_needed"

    /** The days of notice are not over (409). */
    const val WITHDRAWAL_NOTICE_RUNNING = "deposits.withdrawal_notice_running"

    /** The withdrawal is no notice that waits (409). */
    const val WITHDRAWAL_NOT_WAITING = "deposits.withdrawal_not_waiting"

    /** The product does not send its money to the payouts clearing account (409). */
    const val NOT_CLEARED_BY_PAYOUTS = "deposits.not_cleared_by_payouts"

    /** The product does not send its money to the receipts clearing account (409). */
    const val NOT_CLEARED_TO_RECEIPTS = "deposits.not_cleared_to_receipts"

    /** The account no longer holds what the movement added (409). */
    const val REVERSAL_EXCEEDS_BALANCE = "deposits.reversal_exceeds_balance"

    /** A line of an opening does not state what its family needs, or states more (422). */
    const val OPENING_LINE_INVALID = "deposits.opening_line_invalid"

    /** An account is stated twice in one call (422). */
    const val OPENING_LINE_REPEATED = "deposits.opening_line_repeated"

    /** A fixed or call deposit states the term it is in, and nothing else does (422). */
    const val OPENING_TERM_INVALID = "deposits.opening_term_invalid"

    /** An account was last used after the opening date, or its term is not in force on it (422). */
    const val OPENING_LAST_USE_INVALID = "deposits.opening_last_use_invalid"

    /** An account of the batch changed since it was stated (409). */
    const val OPENING_LINE_STALE = "deposits.opening_line_stale"

    /** The tenant has no such account to pledge money of (409). */
    const val HOLD_ACCOUNT_UNKNOWN = "deposits.hold_account_unknown"

    /** Money is already held for this obligation or order (409). */
    const val HOLD_REFERENCE_IN_USE = "deposits.hold_reference_in_use"

    /** No such hold is in force (409). */
    const val HOLD_NOT_ACTIVE = "deposits.hold_not_active"

    /** The request states what its kind does not need, or not what it needs (422). */
    const val REQUEST_DETAILS_INVALID = "deposits.request_details_invalid"

    /** The act cannot be done to the account as it is now, or not yet at all (409). */
    const val REQUEST_NOT_POSSIBLE = "deposits.request_not_possible"

    /** The savings went to the authority as unclaimed, where the member claims them (409). */
    const val UNCLAIMED_AT_AUTHORITY = "deposits.unclaimed_at_authority"

    /** An act on the account already awaits a decision (409). */
    const val REQUEST_PENDING_EXISTS = "deposits.request_pending_exists"

    /** The request is not pending (409). */
    const val REQUEST_NOT_PENDING = "deposits.request_not_pending"

    /** The person who asked may not decide (403). */
    const val REQUEST_SELF_DECISION = "deposits.request_self_decision"

    /** Only the person who asked may withdraw (403). */
    const val REQUEST_NOT_REQUESTER = "deposits.request_not_requester"
}
