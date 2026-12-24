package com.finaxis.platform.member.application.employer

/** The stable refusal codes of the employer register (#540); a detail echoes no value or id. */
object EmployerErrors {
    /** An employer that is not rejected holds the code (409). */
    const val CODE_TAKEN = "member.employer_code_taken"

    /** A registration or change already awaits a decision (409). */
    const val CHANGE_PENDING = "member.employer_change_pending"

    /** The employer's status does not take this proposal (409). */
    const val NOT_CHANGEABLE = "member.employer_not_changeable"

    /** Nothing awaits a decision (409). */
    const val NOT_PENDING = "member.employer_not_pending"

    /** The employer changed since it was read (409). */
    const val STALE = "member.employer_stale"

    /** The proposed name and code are the approved ones (422). */
    const val UNCHANGED = "member.employer_unchanged"

    /** The proposer may not approve or reject (403). */
    const val SELF_DECISION = "member.employer_self_decision"

    /** Only the proposer may withdraw (403). */
    const val NOT_PROPOSER = "member.employer_not_proposer"

    /** A rejection carries no reason (422). */
    const val REASON_REQUIRED = "member.employer_reason_required"

    /** A reason is longer than 500 code points (422). */
    const val REASON_TOO_LONG = "member.employer_reason_too_long"

    /** A code, name or check-off code is blank or too long (422). */
    const val VALUE_INVALID = "member.employer_value_invalid"
}
