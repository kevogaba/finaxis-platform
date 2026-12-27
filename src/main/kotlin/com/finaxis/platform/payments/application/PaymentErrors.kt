package com.finaxis.platform.payments.application

/** The stable refusal codes of the payments module; a detail echoes no value or id. */
object PaymentErrors {
    /** A code the columns cannot hold (422). */
    const val CODE_INVALID = "payments.code_invalid"

    /** A name the columns cannot hold (422). */
    const val NAME_INVALID = "payments.name_invalid"

    /** The act needs a reason (422). */
    const val REASON_REQUIRED = "payments.reason_required"

    /** A reason is longer than 500 code points (422). */
    const val REASON_TOO_LONG = "payments.reason_too_long"

    /** An amount is not positive or does not fit the currency (422). */
    const val AMOUNT_INVALID = "payments.amount_invalid"

    /** A stated split names an obligation twice (422). */
    const val SPLIT_DUPLICATE = "payments.split_duplicate"

    /** A part of a stated split names no obligation of the member (422). */
    const val SPLIT_UNKNOWN = "payments.split_obligation_unknown"

    /** A part of a stated split is more than its obligation can take (422). */
    const val SPLIT_EXCEEDED = "payments.split_obligation_exceeded"

    /** A stated split does not add up to the receipt (422). */
    const val SPLIT_TOTAL = "payments.split_total_mismatch"

    /** The tenant already has a file profile of this code (409). */
    const val PROFILE_CODE_TAKEN = "payments.file_profile_code_taken"

    /** A layout that could not read or write its kind of file (422). */
    const val PROFILE_LAYOUT_INVALID = "payments.file_profile_layout_invalid"

    /** The file profile is already retired (409). */
    const val PROFILE_RETIRED = "payments.file_profile_retired"

    /** A settlement account still uses the file profile (409). */
    const val PROFILE_IN_USE = "payments.file_profile_in_use"

    /** No active file profile of the kind has this id (422). */
    const val PROFILE_NOT_USABLE = "payments.file_profile_not_usable"

    /** A live settlement account has this code (409). */
    const val SETTLEMENT_CODE_TAKEN = "payments.settlement_account_code_taken"

    /** A live settlement account already stands on this GL account (409). */
    const val SETTLEMENT_GL_ACCOUNT_TAKEN = "payments.settlement_account_gl_account_taken"

    /** The mapping set maps no settlement account (422). */
    const val SETTLEMENT_NOT_MAPPED = "payments.settlement_account_not_mapped"

    /** The GL account is not in the tenant's functional currency (422). */
    const val SETTLEMENT_CURRENCY = "payments.settlement_account_currency_not_functional"

    /** The branch is unknown or not active (422). */
    const val SETTLEMENT_BRANCH = "payments.settlement_account_branch_not_active"

    /** An account number, provider code or float limit is not admissible (422). */
    const val SETTLEMENT_INVALID = "payments.settlement_account_invalid"

    /** The settlement account is not pending (409). */
    const val SETTLEMENT_NOT_PENDING = "payments.settlement_account_not_pending"

    /** The settlement account is not approved (409). */
    const val SETTLEMENT_NOT_APPROVED = "payments.settlement_account_not_approved"

    /** The settlement account changed since it was read (409). */
    const val SETTLEMENT_STALE = "payments.settlement_account_stale"

    /** The proposer may not decide their own proposal (403). */
    const val SETTLEMENT_SELF_DECISION = "payments.settlement_account_self_decision"

    /** Only the proposer may withdraw (403). */
    const val SETTLEMENT_NOT_PROPOSER = "payments.settlement_account_not_proposer"
}
