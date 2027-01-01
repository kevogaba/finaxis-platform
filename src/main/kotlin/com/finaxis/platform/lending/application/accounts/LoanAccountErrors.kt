package com.finaxis.platform.lending.application.accounts

/** The stable refusal codes of loan accounts (#609); a detail echoes no value or id. */
object LoanAccountErrors {
    /** The loan is closed or cancelled (409). */
    const val NOT_ACTIVE = "lending.loan_not_active"

    /** The movement takes off more than is owed (409). */
    const val EXCEEDS_BALANCE = "lending.loan_movement_exceeds_balance"

    /** The movement is already undone (409). */
    const val ALREADY_REVERSED = "lending.loan_movement_already_reversed"

    /** The reference names a movement that was undone (409). */
    const val MOVEMENT_REVERSED = "lending.loan_movement_reversed"

    /** The loan is closed, and the movement is not the one that cleared it (409). */
    const val CLOSED = "lending.loan_closed"

    /** The loan was cancelled, so it has no statement (409). */
    const val CANCELLED = "lending.loan_cancelled"

    /** A later schedule of the loan counts on the movement (409). */
    const val RESCHEDULED_SINCE = "lending.loan_rescheduled_since"

    /** The loan never had a schedule of the version asked for (404). */
    const val SCHEDULE_NOT_FOUND = "lending.loan_schedule_not_found"

    /** The amount of a repayment asked about is not one the currency has (422). */
    const val AMOUNT_INVALID = "lending.repayment_amount_invalid"

    /** The amount is more than clears the loan (409). */
    const val ABOVE_CLEARANCE = "lending.repayment_above_clearance"
}
