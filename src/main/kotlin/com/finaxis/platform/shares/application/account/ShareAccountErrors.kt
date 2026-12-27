package com.finaxis.platform.shares.application.account

/** The stable refusal codes of share accounts (#554); a detail echoes no amount, name or id. */
object ShareAccountErrors {
    /** The amount is not positive or does not fit the currency (422). */
    const val AMOUNT_INVALID = "shares.amount_invalid"

    /** The source reference is blank, too long or one the module keeps for itself (422). */
    const val SOURCE_REFERENCE_INVALID = "shares.source_reference_invalid"

    /** The member may not hold more shares: not admitted, leaving or gone (409). */
    const val MEMBER_NOT_ELIGIBLE = "shares.member_not_eligible"

    /** No approved version of the product is in force on the business date (409). */
    const val PRODUCT_NOT_IN_FORCE = "shares.product_not_in_force"

    /** The account is closed (409). */
    const val ACCOUNT_CLOSED = "shares.account_closed"

    /** The member would hold more of the share capital than the law allows (422). */
    const val OWNERSHIP_CAP_EXCEEDED = "shares.ownership_cap_exceeded"

    /** Only a contribution is reversed this way (422). */
    const val NOT_REVERSIBLE = "shares.movement_not_reversible"

    /** The movement is already reversed (409). */
    const val ALREADY_REVERSED = "shares.movement_already_reversed"

    /** A reversal of the movement already awaits a decision (409). */
    const val REVERSAL_PENDING_EXISTS = "shares.reversal_pending_exists"

    /** The account no longer holds what the reversal would take back (409). */
    const val REVERSAL_EXCEEDS_BALANCE = "shares.reversal_exceeds_balance"

    /** The reversal is not pending (409). */
    const val REVERSAL_NOT_PENDING = "shares.reversal_not_pending"

    /** The person who asked may not decide it (403). */
    const val REVERSAL_SELF_DECISION = "shares.reversal_self_decision"

    /** Only the person who asked may withdraw it (403). */
    const val REVERSAL_NOT_PROPOSER = "shares.reversal_not_proposer"

    /** The reference names a payment that has been reversed (409). */
    const val CONTRIBUTION_REVERSED = "shares.contribution_reversed"

    /** The regulatory pack does not let members transfer shares (409). */
    const val TRANSFER_NOT_ALLOWED = "shares.transfer_not_allowed"

    /** The product's terms do not let its shares be transferred (409). */
    const val PRODUCT_NOT_TRANSFERABLE = "shares.product_not_transferable"

    /** The member owes the society (409). */
    const val MEMBER_INDEBTED = "shares.member_indebted"

    /** The account does not hold that much (409). */
    const val TRANSFER_EXCEEDS_BALANCE = "shares.transfer_exceeds_balance"

    /** Part of the amount was not held for the period the regulatory pack asks (409). */
    const val TRANSFER_HELD_TOO_SHORT = "shares.transfer_held_too_short"

    /** The member would keep less than the required shares (409). */
    const val TRANSFER_BELOW_MINIMUM = "shares.transfer_below_minimum"

    /** The society takes payments through receipts only (409). */
    const val PAY_THROUGH_RECEIPT = "shares.pay_through_receipt"

    /** The payment came through a receipt, which is undone instead (409). */
    const val PAID_THROUGH_RECEIPT = "shares.paid_through_receipt"

    /** The posting rule of a payment does not debit the receipts clearing account (409). */
    const val NOT_CLEARED_BY_RECEIPTS = "shares.not_cleared_by_receipts"

    /** Shares are transferred to somebody else (422). */
    const val TRANSFER_TO_SELF = "shares.transfer_to_self"

    /** No member or applicant has the id of the person to receive the shares (422). */
    const val TRANSFEREE_UNKNOWN = "shares.transferee_unknown"

    /** The person to receive the shares is not, or not yet, an active member (409). */
    const val TRANSFEREE_NOT_ACTIVE = "shares.transferee_not_active"

    /** Only a member whose death is recorded has shares to divide among nominees (409). */
    const val MEMBER_NOT_DECEASED = "shares.member_not_deceased"

    /** The committee's minute reference or date is missing or not admissible (422). */
    const val COMMITTEE_MINUTE_INVALID = "shares.committee_minute_invalid"

    /** The transfer is not pending (409). */
    const val TRANSFER_NOT_PENDING = "shares.transfer_not_pending"

    /** The person who asked may not decide it (403). */
    const val TRANSFER_SELF_DECISION = "shares.transfer_self_decision"

    /** Only the person who asked may withdraw it (403). */
    const val TRANSFER_NOT_REQUESTER = "shares.transfer_not_requester"

    /** The loan reference, the approving officers or the notice of an offset is wrong (422). */
    const val OFFSET_GROUNDS_INVALID = "shares.offset_grounds_invalid"

    /** The product's terms or the pack do not let the shares be seized (409). */
    const val NOT_SEIZABLE = "shares.not_seizable"

    /** Shares are netted at exit, and the member is not leaving (409). */
    const val OFFSET_MEMBER_NOT_LEAVING = "shares.offset_member_not_leaving"

    /** The account does not hold that much (409). */
    const val OFFSET_EXCEEDS_BALANCE = "shares.offset_exceeds_balance"

    /** The notice the regulatory pack asks for has not run out (409). */
    const val OFFSET_NOTICE_RUNNING = "shares.offset_notice_running"

    /** The parts of the loan do not make up the offset (422). */
    const val OFFSET_DIVISION_INVALID = "shares.offset_division_invalid"

    /** The offset is not pending (409). */
    const val OFFSET_NOT_PENDING = "shares.offset_not_pending"

    /** The person who asked may not decide it (403). */
    const val OFFSET_SELF_DECISION = "shares.offset_self_decision"

    /** Only the person who asked may withdraw it (403). */
    const val OFFSET_NOT_REQUESTER = "shares.offset_not_requester"

    /** A line of an opening names a product the society does not have (422). */
    const val OPENING_PRODUCT_UNKNOWN = "shares.opening_product_unknown"

    /** An opening has two lines for one member and product (422). */
    const val OPENING_LINE_REPEATED = "shares.opening_line_repeated"

    /** A line of an opening says the member first paid after the opening date (422). */
    const val OPENING_FIRST_PAYMENT_INVALID = "shares.opening_first_payment_invalid"
}
