package com.finaxis.platform.lending.application.applications

/** The stable refusal codes of loan applications (#608); a detail echoes no value or id. */
object LoanApplicationErrors {
    /** No approved terms of the product are in force (409). */
    const val PRODUCT_NOT_IN_FORCE = "lending.product_not_in_force"

    /** The tenant has no such product (422). */
    const val PRODUCT_NOT_FOUND = "lending.product_not_found"

    /** Something the application says cannot be right (422). */
    const val INVALID = "lending.application_invalid"

    /** Somebody changed it since it was read (409). */
    const val STALE = "lending.application_stale"

    /** The application is not in the state the act needs (409). */
    const val WRONG_STATE = "lending.application_wrong_state"

    /** Only the person who wrote it down may change it (403). */
    const val NOT_CAPTOR = "lending.application_not_captor"

    /** Something the law wants an application to say is missing (422). */
    const val INCOMPLETE = "lending.application_incomplete"

    /** The member's standing lets them take no loan (409). */
    const val MEMBER_NOT_ELIGIBLE = "lending.member_not_eligible"

    /** The approval policy of the product has no version in force (409). */
    const val POLICY_NOT_IN_FORCE = "lending.policy_not_in_force"

    /** This kind of file is not added in this state (422). */
    const val DOCUMENT_TYPE_NOT_ALLOWED = "lending.document_type_not_allowed"

    /** The application holds as many files as it may (409). */
    const val DOCUMENT_LIMIT_REACHED = "lending.document_limit_reached"
}
