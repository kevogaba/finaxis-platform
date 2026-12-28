package com.finaxis.platform.deposits.domain

/**
 * The audit actions of the deposits module, one per business act (ADR 0068). Both families share
 * them; each row states its family.
 */
object DepositAuditActions {
    /** A product was created. */
    const val PRODUCT_CREATE = "deposit_product.create"

    /** A version of a product's terms was proposed. */
    const val PRODUCT_PROPOSE = "deposit_product.propose"

    /** A version was approved, or an approval was refused. */
    const val PRODUCT_APPROVE = "deposit_product.approve"

    /** A version was rejected, or a rejection was refused. */
    const val PRODUCT_REJECT = "deposit_product.reject"

    /** A version was withdrawn, or a withdrawal was refused. */
    const val PRODUCT_WITHDRAW = "deposit_product.withdraw"

    /** An account was opened. */
    const val ACCOUNT_OPEN = "deposit_account.open"

    /** What is stated about a savings account changed. */
    const val ACCOUNT_CHANGE = "deposit_account.change"

    /** Where the yearly interest on an account goes was chosen. */
    const val ACCOUNT_INTEREST_ROUTE = "deposit_account.interest_route"

    /** What a member agreed to pay each month was recorded. */
    const val ACCOUNT_PLAN = "deposit_account.contribution_plan"

    /** An act on an account was asked for. */
    const val REQUEST_CREATE = "deposit_account_request.create"

    /** An act was approved and done, or an approval was refused. */
    const val REQUEST_APPROVE = "deposit_account_request.approve"

    /** An act was rejected, or a rejection was refused. */
    const val REQUEST_REJECT = "deposit_account_request.reject"

    /** A request was withdrawn, or a withdrawal was refused. */
    const val REQUEST_WITHDRAW = "deposit_account_request.withdraw"

    /** Money received was credited to an account. */
    const val MOVEMENT_CREDIT = "deposit_movement.credit"

    /** Money moved from one account to another; each account has its own row. */
    const val MOVEMENT_TRANSFER = "deposit_movement.transfer"

    /** Savings were paid out to the member. */
    const val MOVEMENT_WITHDRAW = "deposit_movement.withdraw"

    /** A charge of the product was taken. */
    const val MOVEMENT_CHARGE = "deposit_movement.charge"

    /** The charges of a month were taken from the accounts of a product and branch. */
    const val CHARGE_MONTH = "deposit_charge.month"

    /** A standing instruction was given. */
    const val INSTRUCTION_CREATE = "standing_instruction.create"

    /** A standing instruction was paused. */
    const val INSTRUCTION_PAUSE = "standing_instruction.pause"

    /** A paused standing instruction was resumed. */
    const val INSTRUCTION_RESUME = "standing_instruction.resume"

    /** A standing instruction was ended. */
    const val INSTRUCTION_END = "standing_instruction.end"

    /** A member gave notice of a large withdrawal. */
    const val NOTICE_GIVE = "savings_withdrawal_notice.give"

    /** A notice was taken back unused. */
    const val NOTICE_CANCEL = "savings_withdrawal_notice.cancel"

    /** A term of a fixed or call deposit was placed. */
    const val TERM_PLACE = "deposit_term.place"

    /** What becomes of the money of a term was changed. */
    const val TERM_INSTRUCT = "deposit_term.instruct"

    /** A call deposit was called. */
    const val TERM_CALL = "deposit_term.call"

    /** A term was over and its interest paid; the row says what became of the money. */
    const val TERM_MATURE = "deposit_term.mature"

    /** A term was ended before its day. */
    const val TERM_END = "deposit_term.end"

    /** Money of an account was pledged; a legal order's record is its request. */
    const val HOLD_PLACE = "deposit_hold.place"

    /** A pledge was lowered. */
    const val HOLD_LOWER = "deposit_hold.lower"

    /** A pledge was ended. */
    const val HOLD_RELEASE = "deposit_hold.release"

    /** The interest accounts had earned was added to them. */
    const val INTEREST_PAY = "deposit_interest.pay"

    /** The interest of a year, or an interim rate, was declared. */
    const val DECLARATION_CREATE = "deposit_interest_declaration.create"

    /** A declaration was withdrawn, or a withdrawal was refused. */
    const val DECLARATION_WITHDRAW = "deposit_interest_declaration.withdraw"

    /** A declaration was rejected, or a rejection was refused. */
    const val DECLARATION_REJECT = "deposit_interest_declaration.reject"

    /** A declaration was approved, or an approval was refused. */
    const val DECLARATION_APPROVE = "deposit_interest_declaration.approve"

    /** The minute of the general meeting was attached to a declaration. */
    const val DECLARATION_ATTACH_MINUTE = "deposit_interest_declaration.attach_minute"

    /** The members were asked to be paid what was declared. */
    const val DECLARATION_PAY = "deposit_interest_declaration.pay"

    /** A declaration was taken back whole, or a reversal was refused. */
    const val DECLARATION_REVERSE = "deposit_interest_declaration.reverse"

    /** What accounts held was stated for a draft opening batch. */
    const val OPENING_STATE = "deposit_opening.state"

    /** An approved opening batch opened its accounts. */
    const val OPENING_POST = "deposit_opening.post"

    /** A reversed opening batch took back what its accounts opened with. */
    const val OPENING_REVERSE = "deposit_opening.reverse"

    /** A movement was undone. */
    const val MOVEMENT_REVERSE = "deposit_movement.reverse"

    /** Money left an account, or came back, because the society decided so. */
    const val MOVEMENT_DECIDED = "deposit_movement.decided"

    /** An account its member no longer uses turned dormant. */
    const val ACCOUNT_DORMANT = "deposit_account.dormant"

    /** Savings were found unclaimed. */
    const val UNCLAIMED_OPEN = "unclaimed_asset_case.open"

    /** It was recorded that the member or their next of kin was told. */
    const val UNCLAIMED_NOTIFY = "unclaimed_asset_case.notify"

    /** The minute of the general meeting was attached to a case. */
    const val UNCLAIMED_ATTACH_MINUTE = "unclaimed_asset_case.attach_minute"

    /** The end of a case was proposed. */
    const val UNCLAIMED_PROPOSE = "unclaimed_asset_case.propose"

    /** A proposal was withdrawn, or a withdrawal was refused. */
    const val UNCLAIMED_WITHDRAW = "unclaimed_asset_case.withdraw"

    /** A proposal was sent back, or that was refused. */
    const val UNCLAIMED_REJECT = "unclaimed_asset_case.reject"

    /** Unclaimed savings left their account, or an approval was refused. */
    const val UNCLAIMED_APPROVE = "unclaimed_asset_case.approve"

    /** The member came back before the money left. */
    const val UNCLAIMED_RETURN = "unclaimed_asset_case.return"

    /** The member came back and got the money out of the reserve. */
    const val UNCLAIMED_RESTORE = "unclaimed_asset_case.restore"

    /** The member claimed the money from the authority. */
    const val UNCLAIMED_RECLAIM = "unclaimed_asset_case.reclaim"

    /** An account closed because its member left. */
    const val ACCOUNT_CLOSE = "deposit_account.close"

    /** What a leaving member held was sent to them, or to a nominee. */
    const val REFUND_SEND = "deposit_refund.send"

    /** A refund did not arrive, and is owed again. */
    const val REFUND_RETURN = "deposit_refund.return"

    /** A refund that is owed was sent once more. */
    const val REFUND_RESEND = "deposit_refund.resend"

    /** Paying a loan from an account was asked for. */
    const val OFFSET_REQUEST = "deposit_offset.request"

    /** A loan was paid from an account, or an approval was refused. */
    const val OFFSET_APPROVE = "deposit_offset.approve"

    /** An offset was rejected, or a rejection was refused. */
    const val OFFSET_REJECT = "deposit_offset.reject"

    /** An offset was withdrawn, or a withdrawal was refused. */
    const val OFFSET_WITHDRAW = "deposit_offset.withdraw"
}
