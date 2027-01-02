package com.finaxis.platform.creditrisk.application

/** The stable refusal codes of credit risk; a detail echoes no amount, name or id. */
object CreditRiskErrors {
    /** The tenant has no business date (409). */
    const val BUSINESS_DATE_MISSING = "creditrisk.business_date_missing"

    /** The proposer may not decide (403). */
    const val SELF_DECISION = "creditrisk.self_decision"

    /** Somebody with an interest in the loan may not decide (403). */
    const val INTEREST_IN_LOAN = "creditrisk.interest_in_loan"

    /** The amount is not one of the currency, or not above zero (422). */
    const val AMOUNT_INVALID = "creditrisk.amount_invalid"

    /** The tenant has no such admitted member (422). */
    const val MEMBER_NOT_FOUND = "creditrisk.member_not_found"

    /** The borrower, or somebody who signs for them, cannot guarantee their loan (422). */
    const val GUARANTOR_IS_BORROWER = "creditrisk.guarantor_is_borrower"

    /** The application is accepted or ended, or changes only the schedule of a loan (409). */
    const val APPLICATION_NOT_OPEN = "creditrisk.application_not_open"

    /** The member already stands for this loan, or the guarantee is being replaced (409). */
    const val GUARANTEE_EXISTS = "creditrisk.guarantee_exists"

    /** Only a guarantee that holds nothing yet can be cancelled or approved (409). */
    const val GUARANTEE_NOT_REQUESTED = "creditrisk.guarantee_not_requested"

    /** Only a guarantee that holds money of a live loan can be replaced (409). */
    const val GUARANTEE_NOT_ACTIVE = "creditrisk.guarantee_not_active"

    /** The guarantee replaces no other, so nobody has to approve it (409). */
    const val NOT_A_SUBSTITUTION = "creditrisk.not_a_substitution"

    /** The guarantor has not agreed (409). */
    const val CONSENT_MISSING = "creditrisk.consent_missing"

    /** The guarantor may not guarantee at present (409). */
    const val GUARANTOR_NOT_ELIGIBLE = "creditrisk.guarantor_not_eligible"

    /** The guarantor has not enough free deposits and savings (409). */
    const val GUARANTOR_MONEY_TOO_LOW = "creditrisk.guarantor_money_too_low"

    /** The new guarantor stands for less than the one they replace (422). */
    const val REPLACEMENT_TOO_SMALL = "creditrisk.replacement_too_small"
}
