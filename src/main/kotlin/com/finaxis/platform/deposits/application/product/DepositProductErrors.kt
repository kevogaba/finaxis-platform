package com.finaxis.platform.deposits.application.product

/** The stable refusal codes of deposit products (#587); a detail echoes no value or id. */
object DepositProductErrors {
    /** The tenant already has a product of this code (409). */
    const val CODE_TAKEN = "deposits.product_code_taken"

    /** A code or name the columns cannot hold, or a type of the other family (422). */
    const val PRODUCT_INVALID = "deposits.product_invalid"

    /** Terms that the product's family or type does not allow, or the columns cannot hold (422). */
    const val TERMS_INVALID = "deposits.terms_invalid"

    /** The pack does not admit products of this type (422). */
    const val TYPE_NOT_ALLOWED = "deposits.product_type_not_allowed"

    /** The tenant does not take its members' money through receipts yet (409). */
    const val RECEIPTS_REQUIRED = "deposits.receipts_required"

    /** The mapping set does not post the balances to the family's control account (422). */
    const val CONTROL_ACCOUNT_WRONG = "deposits.control_account_wrong"

    /** The tenant has no business date (409). */
    const val BUSINESS_DATE_MISSING = "deposits.business_date_missing"

    /** The version would start before the business date (422). */
    const val EFFECTIVE_FROM_PAST = "deposits.effective_from_past"

    /** The version would start more than one year after the business date (422). */
    const val EFFECTIVE_FROM_TOO_FAR = "deposits.effective_from_too_far"

    /** The version does not start after the approved version it follows (422). */
    const val STARTS_BEFORE_PREDECESSOR = "deposits.starts_before_predecessor"

    /** A version of the product already awaits a decision (409). */
    const val PENDING_EXISTS = "deposits.version_pending_exists"

    /** The version is not pending (409). */
    const val NOT_PENDING = "deposits.version_not_pending"

    /** The proposer may not approve or reject (403). */
    const val SELF_DECISION = "deposits.version_self_decision"

    /** Only the proposer may withdraw (403). */
    const val NOT_PROPOSER = "deposits.version_not_proposer"

    /** A rejection carries no reason (422). */
    const val REASON_REQUIRED = "deposits.reason_required"

    /** A reason is longer than 500 code points (422). */
    const val REASON_TOO_LONG = "deposits.reason_too_long"
}
