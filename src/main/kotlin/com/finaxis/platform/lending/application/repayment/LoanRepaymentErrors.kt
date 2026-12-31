package com.finaxis.platform.lending.application.repayment

/** The stable refusal codes of repayments (#611); a detail echoes no value or id. */
object LoanRepaymentErrors {
    /** The product's rule takes no money out of the receipts clearing account (409). */
    const val NOT_CLEARED_BY_RECEIPTS = "lending.repayment_not_cleared_by_receipts"

    /** The account is not the borrower's (409). */
    const val OFFSET_OF_ANOTHER_MEMBER = "lending.offset_of_another_member"

    /** No request of this id waits for the loan (409). */
    const val OFFSET_NOT_WAITING = "lending.offset_not_waiting"

    /** What the account's product credits is not what the loan is owed on (409). */
    const val OFFSET_MAPPING_INVALID = "lending.offset_mapping_invalid"

    /** The request says too little, or says something of shares about deposits (422). */
    const val OFFSET_INVALID = "lending.offset_invalid"
}
