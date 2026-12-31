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

    /** The decision is not one that the open stage takes, or something of it is wrong (422). */
    const val DECISION_INVALID = "lending.decision_invalid"

    /** The person captured, submitted or already decided on the application (403). */
    const val DECIDER_TOOK_PART = "lending.decider_took_part"

    /** The person is the applicant, signs for them or is related to them (403). */
    const val DECIDER_IS_INTERESTED = "lending.decider_is_interested"

    /** The person did not state that they have no interest in the loan (422). */
    const val INTEREST_NOT_DECLARED = "lending.interest_not_declared"

    /** The loan is above the person's authority limit, or they have none (403). */
    const val AUTHORITY_LIMIT = "lending.authority_limit_exceeded"

    /** The appraisal fails a rule that nobody may approve against here (409). */
    const val APPRAISAL_FAILED = "lending.appraisal_failed"

    /** No approved figure of the society's core capital applies yet (409). */
    const val CORE_CAPITAL_MISSING = "lending.core_capital_missing"

    /** Nothing can confirm guarantors or collateral yet (409). */
    const val SECURITY_PROVIDER_MISSING = "lending.security_provider_missing"

    /** The security that the loan needs is not there (409). */
    const val SECURITY_NOT_MET = "lending.security_not_met"

    /** The last day on which the offer could be accepted is over (409). */
    const val OFFER_EXPIRED = "lending.offer_expired"

    /** Not a loan of the member, or not one this kind of application can change (422). */
    const val CHANGED_LOAN_INVALID = "lending.changed_loan_invalid"

    /** The loan to change is closed or cancelled (409). */
    const val CHANGED_LOAN_NOT_RUNNING = "lending.changed_loan_not_running"

    /** Another open application is about the same loan (409). */
    const val CHANGE_PENDING = "lending.loan_change_pending"

    /** The product pays no earlier loan off (409). */
    const val TOP_UP_NOT_ALLOWED = "lending.top_up_not_allowed"

    /** The amount does not cover what is owed on the loan (409). */
    const val BELOW_WHAT_IS_OWED = "lending.amount_below_what_is_owed"

    /** The product's offers are accepted another way (409). */
    const val ACCEPTANCE_METHOD = "lending.acceptance_method_not_allowed"

    /** Not the people, or too few of those, who sign for the member (422). */
    const val SIGNATORIES_INVALID = "lending.signatories_invalid"

    /** This kind of file is not added in this state (422). */
    const val DOCUMENT_TYPE_NOT_ALLOWED = "lending.document_type_not_allowed"

    /** The application holds as many files as it may (409). */
    const val DOCUMENT_LIMIT_REACHED = "lending.document_limit_reached"

    /** What the appraisal went by was erased with the applicant's data (409). */
    const val FIGURES_ERASED = "lending.appraisal_erased"
}
