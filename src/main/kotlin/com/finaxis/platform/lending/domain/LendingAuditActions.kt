package com.finaxis.platform.lending.domain

/** The audit actions of the module. A refused act is recorded under the action it attempted. */
object LendingAuditActions {
    /** A version of an approval policy was proposed. */
    const val POLICY_PROPOSE = "loan_policy.propose"

    /** A version was approved, or an approval was refused. */
    const val POLICY_APPROVE = "loan_policy.approve"

    /** A version was rejected, or a rejection was refused. */
    const val POLICY_REJECT = "loan_policy.reject"

    /** A version was withdrawn, or a withdrawal was refused. */
    const val POLICY_WITHDRAW = "loan_policy.withdraw"

    /** An entry of the insider register was proposed. */
    const val INSIDER_PROPOSE = "loan_insider.propose"

    /** An entry was approved, or an approval was refused. */
    const val INSIDER_APPROVE = "loan_insider.approve"

    /** An entry was rejected, or a rejection was refused. */
    const val INSIDER_REJECT = "loan_insider.reject"

    /** An entry was withdrawn, or a withdrawal was refused. */
    const val INSIDER_WITHDRAW = "loan_insider.withdraw"

    /** The end of an entry was asked for. */
    const val INSIDER_END_PROPOSE = "loan_insider.end_propose"

    /** The end of an entry was agreed, or the agreement was refused. */
    const val INSIDER_END_APPROVE = "loan_insider.end_approve"

    /** The request to end an entry was dropped. */
    const val INSIDER_END_CANCEL = "loan_insider.end_cancel"

    /** A core capital figure was stated. */
    const val CORE_CAPITAL_PROPOSE = "core_capital.propose"

    /** A figure was approved, or an approval was refused. */
    const val CORE_CAPITAL_APPROVE = "core_capital.approve"

    /** A figure was rejected, or a rejection was refused. */
    const val CORE_CAPITAL_REJECT = "core_capital.reject"

    /** A figure was withdrawn, or a withdrawal was refused. */
    const val CORE_CAPITAL_WITHDRAW = "core_capital.withdraw"

    /** A loan product was created. */
    const val PRODUCT_CREATE = "loan_product.create"

    /** Terms of a product were proposed. */
    const val PRODUCT_PROPOSE = "loan_product.propose"

    /** Terms were approved, or an approval was refused. */
    const val PRODUCT_APPROVE = "loan_product.approve"

    /** Terms were rejected, or a rejection was refused. */
    const val PRODUCT_REJECT = "loan_product.reject"

    /** Terms were withdrawn, or a withdrawal was refused. */
    const val PRODUCT_WITHDRAW = "loan_product.withdraw"

    /** An application was written down. */
    const val APPLICATION_START = "loan_application.start"

    /** A draft was changed. */
    const val APPLICATION_AMEND = "loan_application.amend"

    /** An application was handed in, or handing it in was refused. */
    const val APPLICATION_SUBMIT = "loan_application.submit"

    /** An application was taken back. */
    const val APPLICATION_WITHDRAW = "loan_application.withdraw"

    /** A stage of the product was decided, or a decision was refused. */
    const val STAGE_APPRAISE = "loan.appraise"

    /** A recommendation was given, or was refused. */
    const val STAGE_RECOMMEND = "loan.recommend"

    /** An officer decided on a loan, or was refused. */
    const val STAGE_APPROVE = "loan.approve"

    /** A member of the credit committee decided on a loan, or was refused. */
    const val STAGE_COMMITTEE = "loan.committee_approve"

    /** A member of the board decided on a loan, or was refused. */
    const val STAGE_BOARD = "loan.board_approve"

    /** Nobody accepted an offer in time. */
    const val OFFER_EXPIRE = "loan_offer.expire"

    /** The applicant accepted the offer. */
    const val OFFER_ACCEPT = "loan_offer.accept"

    /** A loan, or a part of it, was paid out, or paying it was refused. */
    const val LOAN_PAY_OUT = "loan.disburse"

    /** A payout never reached the member. */
    const val LOAN_PAYOUT_RETURN = "loan_payout.return"

    /** A file was added to an application. */
    const val DOCUMENT_ADD = "loan_document.add"

    /** A file was taken off a draft. */
    const val DOCUMENT_REMOVE = "loan_document.remove"

    /** A file was opened. */
    const val DOCUMENT_VIEW = "loan_document.view"

    /** What an applicant said of their money was read. */
    const val FINANCES_VIEW = "loan_finances.view"

    /** Somebody asked to pay a loan from the member's own accounts, or approved it. */
    const val LOAN_OFFSET = "loan.offset"

    /** Somebody asked to waive part of a loan. */
    const val LOAN_WAIVER_REQUEST = "loan_waiver.request"

    /** A waiver was approved and taken off the loan. */
    const val LOAN_WAIVER_APPROVE = "loan_waiver.approve"

    /** A waiver was rejected. */
    const val LOAN_WAIVER_REJECT = "loan_waiver.reject"

    /** Whoever asked for a waiver took it back. */
    const val LOAN_WAIVER_WITHDRAW = "loan_waiver.withdraw"

    /** A loan account was opened. */
    const val LOAN_OPEN = "loan_account.open"

    /** A loan got another schedule. */
    const val LOAN_RESCHEDULE = "loan_account.reschedule"

    /** A decided new schedule was given to a loan. */
    const val LOAN_CHANGE_APPLY = "loan_change.apply"

    /** A loan of which nothing reached the member was cancelled. */
    const val LOAN_CANCEL = "loan_account.cancel"

    /** A loan stopped earning interest, or earns it again. */
    const val LOAN_ACCRUAL = "loan_account.accrual"

    /** Something was posted to a loan. */
    const val LOAN_MOVE = "loan_account.move"

    /** Old loans of an opening batch were stated. */
    const val LOAN_OPENING_STATE = "loan_opening.state"

    /** An opening batch opened its loans. */
    const val LOAN_OPENING_POST = "loan_opening.post"

    /** An opening batch was reversed, which cancelled its loans. */
    const val LOAN_OPENING_REVERSE = "loan_opening.reverse"

    /** What was posted to a loan was undone. */
    const val LOAN_MOVE_REVERSE = "loan_account.reverse"
}
