package com.finaxis.platform.payments.domain

/** The audit actions of the payments module, one per business act (ADR 0067). */
object PaymentAuditActions {
    /** A file profile was created. */
    const val PROFILE_CREATE = "file_profile.create"

    /** A file profile was retired. */
    const val PROFILE_RETIRE = "file_profile.retire"

    /** A settlement account was proposed. */
    const val SETTLEMENT_PROPOSE = "settlement_account.propose"

    /** A settlement account was approved, or an approval was refused. */
    const val SETTLEMENT_APPROVE = "settlement_account.approve"

    /** A settlement account was rejected, or a rejection was refused. */
    const val SETTLEMENT_REJECT = "settlement_account.reject"

    /** A settlement account was withdrawn, or a withdrawal was refused. */
    const val SETTLEMENT_WITHDRAW = "settlement_account.withdraw"

    /** The settings of an approved settlement account were edited. */
    const val SETTLEMENT_UPDATE = "settlement_account.update"

    /** A settlement account was closed. */
    const val SETTLEMENT_CLOSE = "settlement_account.close"

    /** A till or vault was created. */
    const val TILL_CREATE = "till.create"

    /** A till's name or limit was edited. */
    const val TILL_UPDATE = "till.update"

    /** A till was closed for good. */
    const val TILL_CLOSE = "till.close"

    /** A person took a till for the day. */
    const val SESSION_OPEN = "till_session.open"

    /** A session's cash was counted. */
    const val SESSION_COUNT = "till_session.count"

    /** A counted session went on taking cash. */
    const val SESSION_RESUME = "till_session.resume"

    /** A session was closed. */
    const val SESSION_CLOSE = "till_session.close"

    /** A closed session was reopened, or that was refused. */
    const val SESSION_REOPEN = "till_session.reopen"

    /** The excess or shortage of a counted till was approved and posted, or that was refused. */
    const val VARIANCE_APPROVE = "till_session.approve_variance"

    /** The cash counted in the tills became their opening balance. */
    const val TILL_OPENING_POST = "till_opening.post"

    /** The tills' opening balance was taken back. */
    const val TILL_OPENING_REVERSE = "till_opening.reverse"

    /** A cash transfer was asked for. */
    const val TRANSFER_REQUEST = "cash_transfer.request"

    /** A cash transfer was approved, or an approval was refused. */
    const val TRANSFER_APPROVE = "cash_transfer.approve"

    /** A cash transfer was rejected, or a rejection was refused. */
    const val TRANSFER_REJECT = "cash_transfer.reject"

    /** A cash transfer was withdrawn, or a withdrawal was refused. */
    const val TRANSFER_WITHDRAW = "cash_transfer.withdraw"

    /** An approved cash transfer was called off. */
    const val TRANSFER_CANCEL = "cash_transfer.cancel"

    /** A cash transfer arrived and was posted. */
    const val TRANSFER_RECEIVE = "cash_transfer.receive"

    /** A transfer with a bank or float was asked for (#576). */
    const val TREASURY_REQUEST = "treasury_transfer.request"

    /** A treasury transfer was approved, or an approval was refused. */
    const val TREASURY_APPROVE = "treasury_transfer.approve"

    /** A treasury transfer was rejected, or a rejection was refused. */
    const val TREASURY_REJECT = "treasury_transfer.reject"

    /** A treasury transfer was withdrawn, or a withdrawal was refused. */
    const val TREASURY_WITHDRAW = "treasury_transfer.withdraw"

    /** A treasury transfer left. */
    const val TREASURY_SEND = "treasury_transfer.send"

    /** A treasury transfer arrived. */
    const val TREASURY_RECEIVE = "treasury_transfer.receive"

    /** A treasury transfer was called off. */
    const val TREASURY_CANCEL = "treasury_transfer.cancel"

    /** A statement file was uploaded. */
    const val STATEMENT_IMPORT = "statement.import"

    /** An account to pay a member on was proposed. */
    const val PAYOUT_ACCOUNT_PROPOSE = "member_payout_account.propose"

    /** The details of a proposed payout account were opened. */
    const val PAYOUT_ACCOUNT_OPEN = "member_payout_account.open"

    /** A payout account was approved, or an approval was refused. */
    const val PAYOUT_ACCOUNT_APPROVE = "member_payout_account.approve"

    /** A payout account was rejected, or a rejection was refused. */
    const val PAYOUT_ACCOUNT_REJECT = "member_payout_account.reject"

    /** A payout account was withdrawn, or a withdrawal was refused. */
    const val PAYOUT_ACCOUNT_WITHDRAW = "member_payout_account.withdraw"

    /** A payout account is no longer used. */
    const val PAYOUT_ACCOUNT_END = "member_payout_account.end"

    /** Another way to pay a payout was chosen. */
    const val PAYOUT_CHANNEL = "payout.choose_channel"

    /** A payout was called off. */
    const val PAYOUT_CANCEL = "payout.cancel"

    /** A payout reached the member. */
    const val PAYOUT_CONFIRM = "payout.confirm"

    /** A payout did not reach the member. */
    const val PAYOUT_FAIL = "payout.fail"

    /** Payouts were put in a batch. */
    const val PAYOUT_BATCH_PREPARE = "payout_batch.prepare"

    /** A payout batch was approved, or an approval was refused. */
    const val PAYOUT_BATCH_APPROVE = "payout_batch.approve"

    /** A payout batch was rejected, or a rejection was refused. */
    const val PAYOUT_BATCH_REJECT = "payout_batch.reject"

    /** A payout batch was withdrawn, or a withdrawal was refused. */
    const val PAYOUT_BATCH_WITHDRAW = "payout_batch.withdraw"

    /** The file of a payout batch was made. */
    const val PAYOUT_BATCH_EXPORT = "payout_batch.export"

    /** The file of a payout batch was downloaded. */
    const val PAYOUT_BATCH_DOWNLOAD = "payout_batch.download"

    /** Every payout still open in a batch was confirmed. */
    const val PAYOUT_BATCH_SETTLE = "payout_batch.settle"

    /** Money was received, or held money was applied. */
    const val RECEIPT_RECORD = "receipt.record"

    /** Undoing a receipt was asked for. */
    const val RECEIPT_REVERSAL_REQUEST = "receipt.request_reversal"

    /** A receipt was undone, or an approval was refused. */
    const val RECEIPT_REVERSAL_APPROVE = "receipt.approve_reversal"

    /** Undoing a receipt was rejected, or a rejection was refused. */
    const val RECEIPT_REVERSAL_REJECT = "receipt.reject_reversal"

    /** A request to undo a receipt was withdrawn, or a withdrawal was refused. */
    const val RECEIPT_REVERSAL_WITHDRAW = "receipt.withdraw_reversal"

    /** Money held for a member goes back to them. */
    const val HELD_MONEY_PAY_OUT = "held_money.pay_out"

    /** The check-off month of an employer was opened. */
    const val CHECKOFF_OPEN = "checkoff_cycle.open"

    /** A deduction schedule was asked for. */
    const val CHECKOFF_REQUEST_SCHEDULE = "checkoff_cycle.request_schedule"

    /** The file of a deduction schedule was downloaded. */
    const val CHECKOFF_DOWNLOAD = "checkoff_cycle.download"

    /** Somebody said whose unidentified money it is, or that it was sent back. */
    const val SUSPENSE_REQUEST = "suspense.request_resolution"

    /** Unidentified money was settled, or an approval was refused. */
    const val SUSPENSE_APPROVE = "suspense.approve_resolution"

    /** What was said of unidentified money was rejected, or a rejection was refused. */
    const val SUSPENSE_REJECT = "suspense.reject_resolution"

    /** What was said of unidentified money was withdrawn, or a withdrawal was refused. */
    const val SUSPENSE_WITHDRAW = "suspense.withdraw_resolution"

    /** Allowed a payout in cash to be paid (#578). */
    const val PAYOUT_APPROVE = "payout.approve"

    /** Paid a payout out of a till. */
    const val PAYOUT_PAY_CASH = "payout.pay_cash"

    /** Asked for cash above one's own limit. */
    const val TELLER_REQUEST = "teller_approval.request"

    /** Allowed another person's cash above their limit. */
    const val TELLER_APPROVE = "teller_approval.approve"

    /** Refused it. */
    const val TELLER_REJECT = "teller_approval.reject"

    /** Took one's own request back. */
    const val TELLER_WITHDRAW = "teller_approval.withdraw"

    /** Did what was allowed. */
    const val TELLER_USE = "teller_approval.use"

    /** Asked for the lines of a statement to be matched again (#579). */
    const val STATEMENT_MATCH = "statement.request_matching"

    /** Settled an exception, or was refused for having had a part in it. */
    const val RECONCILIATION_RESOLVE = "reconciliation_exception.resolve"

    /** Said why something stays open when a business day ends (#582). */
    const val DAY_END_CARRY_FORWARD = "day_end.carry_forward"

    /** The bank has the money of a member's cheque (#580). */
    const val CHEQUE_CLEAR = "cheque.clear"

    /** The bank did not honour a member's cheque. */
    const val CHEQUE_BOUNCE = "cheque.bounce"

    /** Drew a cheque for a payout. */
    const val CHEQUE_DRAW = "cheque.draw"

    /** The bank paid a cheque of the society. */
    const val CHEQUE_PRESENT = "cheque.present"

    /** Stopped a cheque the bank had not paid. */
    const val CHEQUE_CANCEL = "cheque.cancel"

    /** Closed an employer's month (#581). */
    const val CHECKOFF_CLOSE = "checkoff_cycle.close"

    /** Uploaded what an employer says it deducted. */
    const val REMITTANCE_UPLOAD = "checkoff_remittance.upload"

    /** Named the payment, and who stays unpaid. */
    const val REMITTANCE_SUBMIT = "checkoff_remittance.submit"

    /** Agreed to who stays unpaid. */
    const val REMITTANCE_APPROVE = "checkoff_remittance.approve"

    /** Refused it. */
    const val REMITTANCE_REJECT = "checkoff_remittance.reject"

    /** Took a remittance back. */
    const val REMITTANCE_WITHDRAW = "checkoff_remittance.withdraw"

    /** Asked for the crediting to go on. */
    const val REMITTANCE_RESUME = "checkoff_remittance.resume"
}
