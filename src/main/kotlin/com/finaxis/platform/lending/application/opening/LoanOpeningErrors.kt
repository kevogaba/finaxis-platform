package com.finaxis.platform.lending.application.opening

/** The stable refusal codes of old loans (#618); a detail echoes no value or id. */
object LoanOpeningErrors {
    /** The tenant has no such loan product (422). */
    const val PRODUCT_UNKNOWN = "lending.opening_product_unknown"

    /** The product has no approved terms to hold the loan under (422). */
    const val TERMS_MISSING = "lending.opening_terms_missing"

    /** The number is not one a loan can have (422). */
    const val NUMBER_INVALID = "lending.opening_number_invalid"

    /** The same number is stated twice (422). */
    const val NUMBER_REPEATED = "lending.opening_number_repeated"

    /** Another loan has the number (422). */
    const val NUMBER_TAKEN = "lending.opening_number_taken"

    /** The amounts do not fit the currency or each other (422). */
    const val AMOUNT_INVALID = "lending.opening_amount_invalid"

    /** The dates do not fit the opening date or each other (422). */
    const val DATE_INVALID = "lending.opening_date_invalid"

    /** The instalments that are left do not fit what is owed (422). */
    const val INSTALMENTS_INVALID = "lending.opening_instalments_invalid"

    /** The rate or the count of restructures is out of range (422). */
    const val TERMS_INVALID = "lending.opening_loan_terms_invalid"

    /** The member was never admitted, is leaving or has left (422, or 409 at approval). */
    const val MEMBER_NOT_ELIGIBLE = "lending.opening_member_not_eligible"

    /** A stated loan no longer fits, so it has to be stated again (409). */
    const val LINE_STALE = "lending.opening_line_stale"

    /** The charges and penalties differ from the batch's line for them (409). */
    const val FEES_DIFFER = "lending.opening_fees_differ"

    /** The member's deposits do not cover what is to be pledged (409). */
    const val PLEDGE_TOO_HIGH = "lending.opening_pledge_too_high"

    /** Something happened to a loan since it was opened (409). */
    const val LOAN_MOVED = "lending.opening_loan_moved"
}
