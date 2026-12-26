package com.finaxis.platform.shares.domain

/** The audit actions of the shares module, one per business act (ADR 0064). */
object ShareAuditActions {
    /** A share product was created. */
    const val PRODUCT_CREATE = "share_product.create"

    /** A version of a product's terms was proposed. */
    const val PRODUCT_PROPOSE = "share_product.propose"

    /** A version was approved, or an approval was refused. */
    const val PRODUCT_APPROVE = "share_product.approve"

    /** A version was rejected, or a rejection was refused. */
    const val PRODUCT_REJECT = "share_product.reject"

    /** A version was withdrawn, or a withdrawal was refused. */
    const val PRODUCT_WITHDRAW = "share_product.withdraw"

    /** A member paid for shares. */
    const val CONTRIBUTE = "share_movement.contribute"

    /** A movement was reversed. */
    const val MOVEMENT_REVERSE = "share_movement.reverse"

    /** A reversal was asked for. */
    const val REVERSAL_REQUEST = "share_reversal.request"

    /** A reversal was approved, or an approval was refused. */
    const val REVERSAL_APPROVE = "share_reversal.approve"

    /** A reversal was rejected, or a rejection was refused. */
    const val REVERSAL_REJECT = "share_reversal.reject"

    /** A reversal request was withdrawn, or a withdrawal was refused. */
    const val REVERSAL_WITHDRAW = "share_reversal.withdraw"

    /** Shares left or reached an account by a transfer; one row for each. */
    const val MOVEMENT_TRANSFER = "share_movement.transfer"

    /** A transfer was asked for. */
    const val TRANSFER_REQUEST = "share_transfer.request"

    /** A transfer was approved, or an approval was refused. */
    const val TRANSFER_APPROVE = "share_transfer.approve"

    /** A transfer was rejected, or a rejection was refused. */
    const val TRANSFER_REJECT = "share_transfer.reject"

    /** A transfer request was withdrawn, or a withdrawal was refused. */
    const val TRANSFER_WITHDRAW = "share_transfer.withdraw"

    /** What members had paid was stated for a draft opening batch; one row for each call. */
    const val OPENING_STATE = "share_opening.state"

    /** Shares were set off against a part of a loan. */
    const val MOVEMENT_OFFSET = "share_movement.offset"

    /** An offset was asked for. */
    const val OFFSET_REQUEST = "share_offset.request"

    /** An offset was approved, or an approval was refused. */
    const val OFFSET_APPROVE = "share_offset.approve"

    /** An offset was rejected, or a rejection was refused. */
    const val OFFSET_REJECT = "share_offset.reject"

    /** An offset request was withdrawn, or a withdrawal was refused. */
    const val OFFSET_WITHDRAW = "share_offset.withdraw"

    /** A dividend was declared as a draft. */
    const val DIVIDEND_DECLARE = "dividend.declare"

    /** The rates of a draft dividend were set, which computes it again. */
    const val DIVIDEND_SET_RATES = "dividend.set_rates"

    /** A draft dividend was computed again. */
    const val DIVIDEND_RECOMPUTE = "dividend.recompute"

    /** A draft dividend was cancelled. */
    const val DIVIDEND_CANCEL = "dividend.cancel"

    /** The capital evidence of a draft dividend was attached. */
    const val DIVIDEND_ATTACH_EVIDENCE = "dividend.attach_evidence"

    /** A dividend was submitted for approval. */
    const val DIVIDEND_SUBMIT = "dividend.submit"

    /** A submitter took a dividend back to a draft. */
    const val DIVIDEND_WITHDRAW = "dividend.withdraw"

    /** A checker returned a dividend for a correction. */
    const val DIVIDEND_RETURN = "dividend.return"

    /** A dividend was approved, which posts it. */
    const val DIVIDEND_APPROVE = "dividend.approve"

    /** A posted dividend was sent to be paid out to the members. */
    const val DIVIDEND_PAY_OUT = "dividend.pay_out"

    /** A dividend, or a part of one, became shares. */
    const val MOVEMENT_REINVEST = "share_movement.reinvest"

    /** Where an account's dividends go was changed. */
    const val PAYOUT_ROUTE_SET = "share_account.set_payout_route"

    /** The empty account of a member who left was closed. */
    const val ACCOUNT_CLOSE = "share_account.close"

    /** A posted dividend was reversed whole. */
    const val DIVIDEND_REVERSE = "dividend.reverse"

    /** An approved opening batch opened the members' shares; one row for all of them. */
    const val OPENING_POST = "share_opening.post"

    /** A reversed opening batch took them back; one row for all of them. */
    const val OPENING_REVERSE = "share_opening.reverse"
}
