package com.finaxis.platform.lending.application.payout

/** The stable refusal codes of payouts of loans (#610); a detail echoes no value or id. */
object LoanPayoutErrors {
    /** The person approved the loan at its last stage (403). */
    const val PAYER_APPROVED = "lending.payer_approved_loan"

    /** The person is the borrower, signs for them or is related to them (403). */
    const val PAYER_IS_INTERESTED = "lending.payer_is_interested"

    /** The amount is not one that can be paid out now (422). */
    const val AMOUNT_INVALID = "lending.payout_amount_invalid"

    /** The product pays its loans out at once (422). */
    const val TRANCHES_NOT_ALLOWED = "lending.tranches_not_allowed"

    /** Nothing of the approved amount is left to pay out (409). */
    const val FULLY_PAID_OUT = "lending.loan_fully_paid_out"

    /** An instalment of the loan is overdue (409). */
    const val INSTALMENT_OVERDUE = "lending.loan_instalment_overdue"

    /** The loan has no instalment left to repay another part with (409). */
    const val NO_INSTALMENT_LEFT = "lending.loan_no_instalment_left"

    /** The product's accounts do not send a payout where payouts are taken from (409). */
    const val MAPPING_INVALID = "lending.payout_mapping_invalid"

    /** The application is of a kind that is carried out another way (409). */
    const val WRONG_KIND = "lending.application_wrong_kind"

    /** The payout does not cover what clears the earlier loan (409). */
    const val REFINANCE_TOO_LOW = "lending.refinance_amount_too_low"

    /** The member has no savings account that takes the money (409). */
    const val SAVINGS_UNAVAILABLE = "lending.savings_unavailable"

    /** The member repaid something of what never reached them (409). */
    const val REPAID_SINCE = "lending.loan_repaid_since_payout"
}
