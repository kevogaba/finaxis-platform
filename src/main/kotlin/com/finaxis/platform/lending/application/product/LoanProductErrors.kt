package com.finaxis.platform.lending.application.product

/** The stable refusal codes of the loan products (#605); a detail echoes no value or id. */
object LoanProductErrors {
    /** Another product of the tenant has the code (409). */
    const val CODE_TAKEN = "lending.product_code_taken"

    /** The terms are none a loan can have (422). */
    const val TERMS_INVALID = "lending.product_terms_invalid"

    /** The tenant does not take its money through receipts yet (409). */
    const val RECEIPTS_REQUIRED = "lending.receipts_required"

    /** The mapping set posts a balance to an account that does not prove it (422). */
    const val CONTROL_ACCOUNT_WRONG = "lending.control_account_wrong"

    /** The tenant has no such policy, or none of its versions applies on the start (422). */
    const val POLICY_NOT_IN_FORCE = "lending.policy_not_in_force"

    /** The longest loan takes more months than the law allows (422). */
    const val TERM_TOO_LONG = "lending.term_too_long"

    /** The law allows no charge for paying early (422). */
    const val PREPAYMENT_CHARGE_NOT_ALLOWED = "lending.prepayment_charge_not_allowed"

    /** The security asked for is less than the law asks (422). */
    const val SECURITY_INSUFFICIENT = "lending.security_insufficient"

    /** A rule asks for less than the by-laws do (422). */
    const val LOOSER_THAN_BYLAW = "lending.looser_than_bylaw"

    /** The law asks for the Authority's approval, and the terms name none (422). */
    const val AUTHORITY_APPROVAL_REQUIRED = "lending.authority_approval_required"

    /** The calculator is asked for a loan the product does not have. */
    const val QUOTE_INVALID = "lending.quote_invalid"
}
