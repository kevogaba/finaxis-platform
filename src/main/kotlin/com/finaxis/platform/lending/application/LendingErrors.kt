package com.finaxis.platform.lending.application

/** The stable refusal codes of the lending set-up (#606); a detail echoes no value or id. */
object LendingErrors {
    /** The tenant has no business date (409). */
    const val BUSINESS_DATE_MISSING = "lending.business_date_missing"

    /** What was proposed does not wait for a decision (409). */
    const val NOT_PENDING = "lending.not_pending"

    /** The proposer may not decide (403). */
    const val SELF_DECISION = "lending.self_decision"

    /** Only the proposer may withdraw (403). */
    const val NOT_PROPOSER = "lending.not_proposer"

    /** A rejection carries no reason (422). */
    const val REASON_REQUIRED = "lending.reason_required"

    /** A reason is longer than 500 code points (422). */
    const val REASON_TOO_LONG = "lending.reason_too_long"

    /** A start before the business date (422). */
    const val EFFECTIVE_FROM_PAST = "lending.effective_from_past"

    /** A start more than one year after the business date (422). */
    const val EFFECTIVE_FROM_TOO_FAR = "lending.effective_from_too_far"

    /** A code, a name or an amount the columns cannot hold (422). */
    const val FIELD_INVALID = "lending.field_invalid"

    /** The stages are not a policy (422). */
    const val POLICY_STAGES_INVALID = "lending.policy_stages_invalid"

    /** The version does not start after the approved one it follows (422). */
    const val STARTS_BEFORE_PREDECESSOR = "lending.starts_before_predecessor"

    /** Something of the same kind already waits for a decision (409). */
    const val PENDING_EXISTS = "lending.pending_exists"

    /** The tenant has no such admitted member (422). */
    const val MEMBER_NOT_FOUND = "lending.member_not_found"

    /** A relation without the capacity `RELATED`, the reverse, or one to oneself (422). */
    const val INSIDER_RELATION_INVALID = "lending.insider_relation_invalid"

    /** The login has no membership of the tenant (422). */
    const val LOGIN_NOT_STAFF = "lending.login_not_staff"

    /** The login is linked to another member (409). */
    const val LOGIN_TAKEN = "lending.login_taken"

    /** The member already has this entry (409). */
    const val INSIDER_EXISTS = "lending.insider_exists"

    /** Only an approved entry that nobody asked to end yet can be ended (409). */
    const val INSIDER_NOT_CURRENT = "lending.insider_not_current"

    /** Nobody asked to end the entry, or its end is already agreed (409). */
    const val INSIDER_END_NOT_ASKED = "lending.insider_end_not_asked"

    /** An end before the start, or before today (422). */
    const val INSIDER_END_INVALID = "lending.insider_end_invalid"

    /** A core capital figure of a day still to come (422). */
    const val AS_OF_IN_FUTURE = "lending.as_of_in_future"
}
