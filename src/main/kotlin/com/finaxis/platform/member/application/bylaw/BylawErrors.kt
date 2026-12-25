package com.finaxis.platform.member.application.bylaw

/** The stable refusal codes of the by-law lifecycle (#534); a detail echoes no value or id. */
object BylawErrors {
    /** A key outside the catalogue (422). */
    const val PARAMETER_UNKNOWN = "member.bylaw_parameter_unknown"

    /** A key stated twice (422). */
    const val PARAMETER_DUPLICATE = "member.bylaw_parameter_duplicate"

    /** A required key is not stated (422). */
    const val PARAMETER_REQUIRED = "member.bylaw_parameter_required"

    /** A value its key's type does not admit (422). */
    const val VALUE_INVALID = "member.bylaw_value_invalid"

    /** A value looser than the law of the version's start date allows (422). */
    const val BEYOND_LEGAL_LIMIT = "member.bylaw_beyond_legal_limit"

    /** A money value in a currency other than the tenant's (422). */
    const val CURRENCY_NOT_FUNCTIONAL = "member.bylaw_currency_not_functional"

    /** A date outside years 1 to 9999 (422). */
    const val DATE_INVALID = "member.bylaw_date_invalid"

    /** The version would start before the business date (422). */
    const val EFFECTIVE_FROM_PAST = "member.bylaw_effective_from_past"

    /** The version would start more than one year after the business date (422). */
    const val EFFECTIVE_FROM_TOO_FAR = "member.bylaw_effective_from_too_far"

    /** The version does not start after the approved version it follows (422). */
    const val STARTS_BEFORE_PREDECESSOR = "member.bylaw_starts_before_predecessor"

    /** A version already awaits a decision (409). */
    const val PENDING_EXISTS = "member.bylaw_pending_exists"

    /** Two proposals took one version number (409). */
    const val VERSION_CONFLICT = "member.bylaw_version_conflict"

    /** The version is not pending (409). */
    const val NOT_PENDING = "member.bylaw_not_pending"

    /** The proposer may not approve or reject (403). */
    const val SELF_DECISION = "member.bylaw_self_decision"

    /** Only the proposer may withdraw (403). */
    const val NOT_PROPOSER = "member.bylaw_not_proposer"

    /** A rejection carries no reason (422). */
    const val REASON_REQUIRED = "member.bylaw_reason_required"

    /** A reason is longer than 500 code points (422). */
    const val REASON_TOO_LONG = "member.bylaw_reason_too_long"
}
