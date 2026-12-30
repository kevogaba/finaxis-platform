package com.finaxis.platform.deposits.application.declaration

/** The stable refusal codes of declared interest (#593); a detail echoes no amount or id. */
object InterestDeclarationErrors {
    /** The rate is not a percentage from 0 to 100 with at most four decimals (422). */
    const val RATE_INVALID = "deposits.interest_rate_invalid"

    /** The product's interest of the year, or an interim rate, is already declared (409). */
    const val ALREADY_DECLARED = "deposits.interest_already_declared"

    /** The fiscal year is unknown, or is not the year the appropriation is of (422). */
    const val YEAR_INVALID = "deposits.interest_year_invalid"

    /** The fiscal year has not ended (409). */
    const val YEAR_NOT_ENDED = "deposits.interest_year_not_ended"

    /** The year is closed, so it can bear no more interest (409). */
    const val YEAR_CLOSED = "deposits.interest_year_closed"

    /** The accounts were brought in during the year, so its balances are not known (409). */
    const val YEAR_INCOMPLETE = "deposits.interest_year_incomplete"

    /** The by-laws take the interest out of the surplus and no appropriation is named (422). */
    const val APPROPRIATION_REQUIRED = "deposits.interest_appropriation_required"

    /** The by-laws make the interest a cost of the year, so no appropriation is named (422). */
    const val APPROPRIATION_NOT_USED = "deposits.interest_appropriation_not_used"

    /** The appropriation is not posted, or set nothing aside for this (422). */
    const val APPROPRIATION_INVALID = "deposits.interest_appropriation_invalid"

    /** The interest comes to more than the appropriation set aside (409). */
    const val APPROPRIATION_EXCEEDED = "deposits.interest_appropriation_exceeded"

    /** The mapping set draws on another account than the one that holds the money (409). */
    const val ACCOUNT_MISMATCH = "deposits.interest_account_mismatch"

    /** The declaration does not await a decision (409). */
    const val NOT_PENDING = "deposits.interest_not_pending"

    /** The person who declared it may not decide (403). */
    const val SELF_DECISION = "deposits.interest_self_decision"

    /** Only the person who declared it may withdraw (403). */
    const val NOT_DECLARER = "deposits.interest_not_declarer"

    /** The interest is not posted, so nobody can be paid (409). */
    const val NOT_POSTED = "deposits.interest_not_posted"

    /** The minute can no longer be attached or changed (409). */
    const val MINUTE_FIXED = "deposits.interest_minute_fixed"

    /** The minute of the general meeting that agreed is not attached (409). */
    const val MINUTE_REQUIRED = "deposits.interest_minute_required"

    /** Nobody is owed anything that can be paid (409). */
    const val NOTHING_TO_PAY = "deposits.interest_nothing_to_pay"

    /** Only interest that is posted and of which nobody was paid can be reversed (409). */
    const val NOT_REVERSIBLE = "deposits.interest_not_reversible"

    /** Another run posted the batch already (409); the job goes on with the next. */
    const val BATCH_GONE = "deposits.interest_batch_gone"
}
