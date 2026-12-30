package com.finaxis.platform.deposits.application.term

/** The stable refusal codes of fixed and call deposits (#596); a detail echoes no value or id. */
object DepositTermErrors {
    /** The account is no fixed or call deposit (409). */
    const val NOT_A_TERM_ACCOUNT = "deposits.not_a_term_account"

    /** The account holds no money to place (409). */
    const val NOTHING_TO_PLACE = "deposits.term_nothing_to_place"

    /** The length of the term is not one the product offers (422). */
    const val LENGTH_INVALID = "deposits.term_length_invalid"

    /** What should become of the money does not suit the deposit or the member (422). */
    const val INSTRUCTION_INVALID = "deposits.term_instruction_invalid"

    /** The account has no such term that runs (409). */
    const val NOT_RUNNING = "deposits.term_not_running"

    /** A call deposit has no last day before it is called, and is called once (409). */
    const val CALL_STATE = "deposits.term_call_state"

    /** The regulatory pack states no tax on interest, so none could be paid at the end (409). */
    const val TAX_NOT_STATED = "deposits.interest_tax_not_stated"

    /** The interest up to yesterday is not worked out yet (409). */
    const val INTEREST_BEHIND = "deposits.interest_behind"
}
