package com.finaxis.platform.shares.application.product

/** The stable refusal codes of share products (#553); a detail echoes no value or id. */
object ShareProductErrors {
    /** The tenant already has a product of this code (409). */
    const val CODE_TAKEN = "shares.product_code_taken"

    /** A code or name the columns cannot hold (422). */
    const val PRODUCT_INVALID = "shares.product_invalid"

    /** An amount or reference the columns cannot hold (422). */
    const val TERMS_INVALID = "shares.terms_invalid"

    /** The pack forbids refunding shares (422). */
    const val REFUND_NOT_ALLOWED = "shares.refund_not_allowed"

    /** The pack forbids seizing compulsory shares (422). */
    const val SEIZURE_NOT_ALLOWED = "shares.seizure_not_allowed"

    /** A raised par value or minimum names no regulator approval (422). */
    const val APPROVAL_REFERENCE_REQUIRED = "shares.approval_reference_required"

    /** A compulsory minimum below the by-laws' (422). */
    const val MINIMUM_BELOW_BYLAWS = "shares.minimum_below_bylaws"

    /** The tenant has no business date (409). */
    const val BUSINESS_DATE_MISSING = "shares.business_date_missing"

    /** The version would start before the business date (422). */
    const val EFFECTIVE_FROM_PAST = "shares.effective_from_past"

    /** The version would start more than one year after the business date (422). */
    const val EFFECTIVE_FROM_TOO_FAR = "shares.effective_from_too_far"

    /** The version does not start after the approved version it follows (422). */
    const val STARTS_BEFORE_PREDECESSOR = "shares.starts_before_predecessor"

    /** A version of the product already awaits a decision (409). */
    const val PENDING_EXISTS = "shares.version_pending_exists"

    /** The version is not pending (409). */
    const val NOT_PENDING = "shares.version_not_pending"

    /** The proposer may not approve or reject (403). */
    const val SELF_DECISION = "shares.version_self_decision"

    /** Only the proposer may withdraw (403). */
    const val NOT_PROPOSER = "shares.version_not_proposer"

    /** A rejection carries no reason (422). */
    const val REASON_REQUIRED = "shares.reason_required"

    /** A reason is longer than 500 code points (422). */
    const val REASON_TOO_LONG = "shares.reason_too_long"
}
