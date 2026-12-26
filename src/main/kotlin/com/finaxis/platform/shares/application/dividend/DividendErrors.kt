package com.finaxis.platform.shares.application.dividend

/** The stable refusal codes of dividends (`shares.*`). */
object DividendErrors {
    /** The appropriation is not posted, or set nothing aside for a dividend (409). */
    const val NOT_APPROPRIATED = "shares.dividend_not_appropriated"

    /** The appropriation already has a dividend that is neither cancelled nor reversed (409). */
    const val ALREADY_DECLARED = "shares.dividend_already_declared"

    /** The regulatory pack does not allow the basis the by-laws name (409). */
    const val BASIS_NOT_ALLOWED = "shares.dividend_basis_not_allowed"

    /** The year is not wholly in the system, so the basis cannot be worked out (409). */
    const val YEAR_INCOMPLETE = "shares.dividend_year_incomplete"

    /** The rates are not one admissible percentage for each named product (422). */
    const val RATES_INVALID = "shares.dividend_rates_invalid"

    /** A rate names a product the society does not have (422). */
    const val PRODUCT_UNKNOWN = "shares.dividend_product_unknown"

    /** The draft waits for its figures, or everyone earns nothing (409). */
    const val NOT_COMPUTED = "shares.dividend_not_computed"

    /** The by-laws changed since the figures were worked out; compute it again (409). */
    const val TERMS_CHANGED = "shares.dividend_terms_changed"

    /** The dividend comes to more than the appropriation set aside (409). */
    const val EXCEEDS_APPROPRIATION = "shares.dividend_exceeds_appropriation"

    /** No statement of the society's capital is attached (409). */
    const val EVIDENCE_MISSING = "shares.dividend_capital_evidence_missing"

    /** The regulatory pack asks for the regulator's approval, and none is named (422). */
    const val REGULATOR_APPROVAL_REQUIRED = "shares.dividend_regulator_approval_required"

    /** The regulator's reference is blank or longer than 200 characters (422). */
    const val REGULATOR_REFERENCE_INVALID = "shares.dividend_regulator_reference_invalid"

    /** A product's mapping set draws on another account than the appropriation filled (409). */
    const val RESERVE_NOT_MAPPED = "shares.dividend_reserve_not_mapped"

    /** A product's mapping set draws on another account than the dividend was credited to (409). */
    const val PAYABLE_NOT_MAPPED = "shares.dividend_payable_not_mapped"

    /** A product that earns, or whose shares are bought, has no approved terms in force (409). */
    const val PRODUCT_NOT_IN_FORCE = "shares.dividend_product_not_in_force"

    /** The declaration is not waiting for a decision (409). */
    const val NOT_PENDING = "shares.dividend_not_pending"

    /** Only the person who submitted the dividend may withdraw it (403). */
    const val NOT_SUBMITTER = "shares.dividend_not_submitter"

    /** A maker of the dividend may not decide it (403). */
    const val SELF_DECISION = "shares.dividend_self_decision"

    /** The declaration is not wholly posted, so it cannot be paid out (409). */
    const val NOT_POSTED = "shares.dividend_not_posted"

    /** Every member of the dividend was already paid out (409). */
    const val NOTHING_TO_PAY = "shares.dividend_nothing_to_pay"

    /** The declaration is not posted, or a member was already paid out of it (409). */
    const val NOT_REVERSIBLE = "shares.dividend_not_reversible"

    /** The batch to post was posted by another run of the job (409). */
    const val BATCH_GONE = "shares.dividend_batch_gone"

    /** The declaration is no longer a draft (409). */
    const val NOT_DRAFT = "shares.dividend_not_draft"
}
