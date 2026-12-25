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

    /** The declaration is no longer a draft (409). */
    const val NOT_DRAFT = "shares.dividend_not_draft"
}
