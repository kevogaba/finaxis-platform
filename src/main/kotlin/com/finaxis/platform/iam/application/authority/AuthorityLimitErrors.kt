package com.finaxis.platform.iam.application.authority

/**
 * The stable refusal codes of the authority limit lifecycle (#508, ADR 0060 K, L and M). A code is
 * the machine value of a refusal and the reason of its `DENIED` audit row; a detail never echoes
 * an amount, a date or an id.
 */
object AuthorityLimitErrors {
    /** The `PLATFORM` organisation holds no tenant limits (`ForbiddenOperationException`, 403). */
    const val PLATFORM_ORGANISATION = "iam.authority_limit_platform_organisation"

    /** The subject does not name exactly the id its type requires (`InvalidOperationException`). */
    const val SUBJECT_INVALID = "iam.authority_limit_subject_invalid"

    /** The role is archived and takes no limit (`ConflictException`, 409). */
    const val ROLE_ARCHIVED = "iam.authority_limit_role_archived"

    /** The user has no membership of the tenant that is not revoked (422). */
    const val USER_NOT_MEMBER = "iam.authority_limit_user_not_member"

    /** The currency is not the tenant's functional one (`InvalidOperationException`). */
    const val CURRENCY_NOT_FUNCTIONAL = "iam.authority_limit_currency_not_functional"

    /** The amount is negative, has more than six decimals or more than seventeen integer digits. */
    const val AMOUNT_INVALID = "iam.authority_limit_amount_invalid"

    /** The window ends before it starts (`InvalidOperationException`). */
    const val WINDOW_INVALID = "iam.authority_limit_window_invalid"

    /** The limit would start before the tenant's business date (`InvalidOperationException`). */
    const val EFFECTIVE_FROM_PAST = "iam.authority_limit_effective_from_past"

    /** The tenant has no business date to judge the start against (`ConflictException`, 409). */
    const val BUSINESS_DATE_MISSING = "iam.authority_limit_business_date_missing"

    /** The successor does not start after the approved limit it follows (422). */
    const val STARTS_BEFORE_PREDECESSOR = "iam.authority_limit_starts_before_predecessor"

    /** A pending proposal already exists for the key (`ConflictException`, 409). */
    const val PENDING_EXISTS = "iam.authority_limit_pending_exists"

    /** The limit is not pending, so the act does not apply to it (`ConflictException`, 409). */
    const val NOT_PENDING = "iam.authority_limit_not_pending"

    /**
     * A limit on oneself, or on a role the caller holds, without `user.assign_self`: the reason of
     * the `DENIED` row. The refusal raised is the named 403 of `user.assign_self`.
     */
    const val SELF_RULE = "iam.authority_limit_self_requires_assign_self"

    /** The proposer may not approve or reject their own proposal (403). */
    const val SELF_DECISION = "iam.authority_limit_self_decision"

    /** Only the proposer may withdraw the proposal (`ForbiddenOperationException`, 403). */
    const val NOT_PROPOSER = "iam.authority_limit_not_proposer"

    /** A rejection carries no reason (`InvalidOperationException`, 422). */
    const val REASON_REQUIRED = "iam.authority_limit_reason_required"

    /** A reason is longer than 500 code points (`InvalidOperationException`, 422). */
    const val REASON_TOO_LONG = "iam.authority_limit_reason_too_long"
}
