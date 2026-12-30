package com.finaxis.platform.deposits.application.unclaimed

/** The refusals of unclaimed savings (#599). */
object UnclaimedErrors {
    /** The case is not in a state that allows the act (409). */
    const val STATE_INVALID = "deposits.unclaimed_state_invalid"

    /** Nobody was told, or a day is before the case or after today (422). */
    const val NOTICE_INVALID = "deposits.unclaimed_notice_invalid"

    /** The notice is not over (409). */
    const val NOTICE_RUNNING = "deposits.unclaimed_notice_running"

    /** The general meeting has to agree, and its minute is not attached (409). */
    const val MINUTE_REQUIRED = "deposits.unclaimed_minute_required"

    /** The person who proposed may not decide (403). */
    const val SELF_DECISION = "deposits.unclaimed_self_decision"

    /** Only the person who proposed may withdraw (403). */
    const val NOT_PROPOSER = "deposits.unclaimed_not_proposer"

    /** The member used the account since (409). */
    const val MEMBER_RETURNED = "deposits.unclaimed_member_returned"

    /** The account is frozen, holds are on it, or nothing is left in it (409). */
    const val ACCOUNT_NOT_READY = "deposits.unclaimed_account_not_ready"

    /** The authority's reference is missing or too long (422). */
    const val REFERENCE_INVALID = "deposits.unclaimed_reference_invalid"
}
