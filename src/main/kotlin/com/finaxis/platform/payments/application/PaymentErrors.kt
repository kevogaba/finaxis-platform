package com.finaxis.platform.payments.application

/** The stable refusal codes of the payments module; a detail echoes no value or id. */
object PaymentErrors {
    /** A code the columns cannot hold (422). */
    const val CODE_INVALID = "payments.code_invalid"

    /** A name the columns cannot hold (422). */
    const val NAME_INVALID = "payments.name_invalid"

    /** The act needs a reason (422). */
    const val REASON_REQUIRED = "payments.reason_required"

    /** A reason is longer than 500 code points (422). */
    const val REASON_TOO_LONG = "payments.reason_too_long"

    /** An amount is not positive or does not fit the currency (422). */
    const val AMOUNT_INVALID = "payments.amount_invalid"

    /** A till's code, kind or limit is not admissible (422). */
    const val TILL_INVALID = "payments.till_invalid"

    /** The tenant already has a till of this code (409). */
    const val TILL_CODE_TAKEN = "payments.till_code_taken"

    /** The branch already has an active vault (409). */
    const val VAULT_EXISTS = "payments.vault_exists"

    /** The till is closed for good (409). */
    const val TILL_CLOSED = "payments.till_closed"

    /** The till changed since it was read (409). */
    const val TILL_STALE = "payments.till_stale"

    /** The till still holds cash (409). */
    const val TILL_NOT_EMPTY = "payments.till_not_empty"

    /** The till has a session that is not closed (409). */
    const val TILL_IN_SESSION = "payments.till_in_session"

    /** A transfer from or to the till is still open (409). */
    const val TILL_IN_USE = "payments.till_in_use"

    /** The till's branch is not active (422). */
    const val TILL_BRANCH = "payments.till_branch_not_active"

    /** The business day is not open, so no cash moves (409). */
    const val DAY_NOT_OPEN = "payments.business_day_not_open"

    /** The person already had a session on this business date (409). */
    const val TELLER_SESSION_EXISTS = "payments.teller_session_exists"

    /** The session, or the till's, is not open for this act (409). */
    const val SESSION_NOT_OPEN = "payments.till_session_not_open"

    /** Only the person who holds the till may do this (403). */
    const val SESSION_NOT_TELLER = "payments.till_session_not_teller"

    /** A person may not reopen their own session (403). */
    const val SESSION_SELF_REOPEN = "payments.till_session_self_reopen"

    /** A count is not in the tenant's notes and coins, or names one twice (422). */
    const val COUNT_INVALID = "payments.cash_count_invalid"

    /** The excess or shortage waits for its approval (409). */
    const val VARIANCE_PENDING = "payments.till_variance_pending"

    /** The session has no excess or shortage that waits (409). */
    const val VARIANCE_NOT_PENDING = "payments.till_variance_not_pending"

    /** The person who holds the till may not approve its excess or shortage (403). */
    const val VARIANCE_SELF_DECISION = "payments.till_variance_self_decision"

    /** Cash moved in a till since the opening balance it would lose was posted (409). */
    const val OPENING_CASH_MOVED = "payments.till_opening_cash_moved"

    /** The till holds something else than was counted (409). */
    const val COUNT_OUTDATED = "payments.cash_count_outdated"

    /** A cash transfer needs two different tills in one currency (422). */
    const val TRANSFER_INVALID = "payments.cash_transfer_invalid"

    /** The transfer would put more in the till than its limit (409). */
    const val TILL_LIMIT_EXCEEDED = "payments.till_limit_exceeded"

    /** The till holds less than the transfer (409). */
    const val CASH_INSUFFICIENT = "payments.till_cash_insufficient"

    /** The transfer is not in the state this act needs (409). */
    const val TRANSFER_NOT_PENDING = "payments.cash_transfer_not_pending"

    /** The transfer is not approved, or was received already (409). */
    const val TRANSFER_NOT_APPROVED = "payments.cash_transfer_not_approved"

    /** The requester may not decide a transfer (403). */
    const val TRANSFER_SELF_DECISION = "payments.cash_transfer_self_decision"

    /** Only the requester may withdraw a transfer (403). */
    const val TRANSFER_NOT_REQUESTER = "payments.cash_transfer_not_requester"

    /** One person holds both tills (403). */
    const val TRANSFER_SAME_HOLDER = "payments.cash_transfer_same_holder"

    /** What was counted is not what was sent (409). */
    const val TRANSFER_MISCOUNTED = "payments.cash_transfer_miscounted"

    /** The transfer was not sent, or arrived already (409). */
    const val TRANSFER_NOT_SENT = "payments.cash_transfer_not_sent"

    /** No unexplained statement line shows that the transfer arrived (409). */
    const val TRANSFER_NOT_SHOWN = "payments.cash_transfer_not_on_statement"

    /** The mapping sets do not keep money in transit in one account (409). */
    const val TRANSIT_NOT_MAPPED = "payments.transit_not_mapped"

    /** The amount is above the actor's authority limit (403). */
    const val AUTHORITY_LIMIT = "payments.authority_limit_exceeded"

    /** The tenant states no `payments_mapping_set_id` (409). */
    const val MAPPING_SET_MISSING = "payments.mapping_set_missing"

    /** A stated split names an obligation twice (422). */
    const val SPLIT_DUPLICATE = "payments.split_duplicate"

    /** A part of a stated split names no obligation of the member (422). */
    const val SPLIT_UNKNOWN = "payments.split_obligation_unknown"

    /** A part of a stated split is more than its obligation can take (422). */
    const val SPLIT_EXCEEDED = "payments.split_obligation_exceeded"

    /** A stated split does not add up to the receipt (422). */
    const val SPLIT_TOTAL = "payments.split_total_mismatch"

    /** The tenant already has a file profile of this code (409). */
    const val PROFILE_CODE_TAKEN = "payments.file_profile_code_taken"

    /** A layout that could not read or write its kind of file (422). */
    const val PROFILE_LAYOUT_INVALID = "payments.file_profile_layout_invalid"

    /** The file profile is already retired (409). */
    const val PROFILE_RETIRED = "payments.file_profile_retired"

    /** A settlement account still uses the file profile (409). */
    const val PROFILE_IN_USE = "payments.file_profile_in_use"

    /** No active file profile of the kind has this id (422). */
    const val PROFILE_NOT_USABLE = "payments.file_profile_not_usable"

    /** A live settlement account has this code (409). */
    const val SETTLEMENT_CODE_TAKEN = "payments.settlement_account_code_taken"

    /** A live settlement account already stands on this GL account (409). */
    const val SETTLEMENT_GL_ACCOUNT_TAKEN = "payments.settlement_account_gl_account_taken"

    /** The mapping set maps no settlement account (422). */
    const val SETTLEMENT_NOT_MAPPED = "payments.settlement_account_not_mapped"

    /** The GL account is not in the tenant's functional currency (422). */
    const val SETTLEMENT_CURRENCY = "payments.settlement_account_currency_not_functional"

    /** The branch is unknown or not active (422). */
    const val SETTLEMENT_BRANCH = "payments.settlement_account_branch_not_active"

    /** An account number, provider code or float limit is not admissible (422). */
    const val SETTLEMENT_INVALID = "payments.settlement_account_invalid"

    /** The settlement account is not pending (409). */
    const val SETTLEMENT_NOT_PENDING = "payments.settlement_account_not_pending"

    /** The settlement account is not approved (409). */
    const val SETTLEMENT_NOT_APPROVED = "payments.settlement_account_not_approved"

    /** A settlement account is not closed while a payout batch out of it is unfinished. */
    const val SETTLEMENT_PAYING_OUT = "payments.settlement_account_paying_out"

    /** A transfer of the settlement account is still open (409). */
    const val SETTLEMENT_IN_USE = "payments.settlement_account_in_use"

    /** The settlement account changed since it was read (409). */
    const val SETTLEMENT_STALE = "payments.settlement_account_stale"

    /** The proposer may not decide their own proposal (403). */
    const val SETTLEMENT_SELF_DECISION = "payments.settlement_account_self_decision"

    /** Only the proposer may withdraw (403). */
    const val SETTLEMENT_NOT_PROPOSER = "payments.settlement_account_not_proposer"

    /** A statement's period is upside down or longer than a year (422). */
    const val STATEMENT_PERIOD_INVALID = "payments.statement_period_invalid"

    /** The settlement account has no statement profile (409). */
    const val STATEMENT_PROFILE_MISSING = "payments.statement_profile_missing"

    /** The account's statement was imported from this very file already (409). */
    const val STATEMENT_DUPLICATE = "payments.statement_duplicate"

    /** The details of a payout account are not admissible (422). */
    const val PAYOUT_ACCOUNT_INVALID = "payments.payout_account_invalid"

    /** The member was never admitted or has left (409). */
    const val PAYOUT_ACCOUNT_MEMBER = "payments.payout_account_member_not_active"

    /** The member already has a proposal of this channel (409). */
    const val PAYOUT_ACCOUNT_WAITING = "payments.payout_account_already_proposed"

    /** The payout account is not in the state this act needs (409). */
    const val PAYOUT_ACCOUNT_STATE = "payments.payout_account_wrong_status"

    /** The proposer may not decide their own proposal (403). */
    const val PAYOUT_ACCOUNT_SELF_DECISION = "payments.payout_account_self_decision"

    /** Only the proposer may withdraw (403). */
    const val PAYOUT_ACCOUNT_NOT_PROPOSER = "payments.payout_account_not_proposer"

    /** The same source reference was used for another payout (409). */
    const val PAYOUT_SOURCE_CONFLICT = "payments.payout_source_conflict"

    /** The payout is not in the state this act needs (409). */
    const val PAYOUT_STATE = "payments.payout_wrong_status"

    /** The payout changed since it was read (409). */
    const val PAYOUT_STALE = "payments.payout_stale"

    /** A nominee is paid in cash or by cheque. */
    const val PAYOUT_NOMINEE_CHANNEL = "payments.payout_nominee_channel"

    /** The product behind the payout never pays this way, as a loan is never paid in cash (409). */
    const val PAYOUT_CHANNEL_NOT_ALLOWED = "payments.payout_channel_not_allowed"

    /** A bank or provider reference is not 1 to 100 characters (422). */
    const val PAYOUT_REFERENCE_INVALID = "payments.payout_reference_invalid"

    /** The settlement account pays nothing by file (422). */
    const val BATCH_ACCOUNT_INVALID = "payments.payout_batch_account_invalid"

    /** The settlement account has no payout file profile (409). */
    const val BATCH_PROFILE_MISSING = "payments.payout_profile_missing"

    /** No payout waits that the account could pay, or a stated one does not (409). */
    const val BATCH_NOTHING_TO_PAY = "payments.payout_not_payable"

    /** The batch is not in the state this act needs (409). */
    const val BATCH_STATE = "payments.payout_batch_wrong_status"

    /** The proposer may not decide their own batch (403). */
    const val BATCH_SELF_DECISION = "payments.payout_batch_self_decision"

    /** Only the proposer may withdraw a batch (403). */
    const val BATCH_NOT_PROPOSER = "payments.payout_batch_not_proposer"

    /** A member in the batch no longer has an approved account (409). */
    const val PAYOUT_ACCOUNT_MISSING = "payments.payout_account_missing"

    /** The file's character set cannot hold a name in the batch (409). */
    const val BATCH_NOT_ENCODABLE = "payments.payout_file_not_encodable"

    /** A payout of the batch still waits to be posted (409). */
    const val BATCH_NOT_ISSUED = "payments.payout_batch_not_issued"

    /** A receipt's reference is not 1 to 100 characters (422). */
    const val RECEIPT_REFERENCE_INVALID = "payments.receipt_reference_invalid"

    /** What the payer typed is longer than 200 characters, or blank (422). */
    const val RECEIPT_PAYER_INVALID = "payments.receipt_payer_reference_invalid"

    /** The day the money moved is after the business date (422). */
    const val RECEIPT_VALUE_DATE = "payments.receipt_value_date_invalid"

    /** The settlement account takes no receipts of this kind (422). */
    const val RECEIPT_ACCOUNT_INVALID = "payments.receipt_account_invalid"

    /** The reference was recorded before, with other facts (409). */
    const val RECEIPT_CONFLICT = "payments.receipt_reference_conflict"

    /** The member has left the society (409). */
    const val RECEIPT_MEMBER_LEFT = "payments.receipt_member_left"

    /** A mapping set does not clear receipts in the receipts clearing account (409). */
    const val CLEARING_NOT_DESIGNATED = "payments.clearing_not_designated"

    /** A product cannot take a stated part of the receipt (409). */
    const val RECEIPT_PART_DECLINED = "payments.receipt_part_declined"

    /** The society holds less for the member than is asked for (409). */
    const val HELD_MONEY_INSUFFICIENT = "payments.held_money_insufficient"

    /** Held money must all be applied; what nothing is due for stays held (409). */
    const val HELD_MONEY_NOT_APPLIED = "payments.held_money_not_applied"

    /** The receipt is not in the state this act needs (409). */
    const val RECEIPT_STATE = "payments.receipt_wrong_status"

    /** A statement proves that the money of the receipt came (409). */
    const val RECEIPT_MATCHED = "payments.receipt_matched"

    /** A request to undo the receipt already waits (409). */
    const val REVERSAL_WAITING = "payments.receipt_reversal_already_requested"

    /** The request to undo a receipt was decided already (409). */
    const val REVERSAL_NOT_PENDING = "payments.receipt_reversal_not_pending"

    /** The requester may not decide on undoing a receipt (403). */
    const val REVERSAL_SELF_DECISION = "payments.receipt_reversal_self_decision"

    /** Only the requester may withdraw (403). */
    const val REVERSAL_NOT_REQUESTER = "payments.receipt_reversal_not_requester"

    /** The employer is not in use (409). */
    const val CHECKOFF_EMPLOYER_INACTIVE = "payments.checkoff_employer_inactive"

    /** The month is not the business date's or the next one (422). */
    const val CHECKOFF_PERIOD_INVALID = "payments.checkoff_period_invalid"

    /** The employer has a cycle for the month (409). */
    const val CHECKOFF_CYCLE_EXISTS = "payments.checkoff_cycle_exists"

    /** The cycle is not in the state this act needs (409). */
    const val CHECKOFF_STATE = "payments.checkoff_wrong_status"

    /** The month of the cycle is not over (409). */
    const val CHECKOFF_PERIOD_OPEN = "payments.checkoff_period_not_over"

    /** The remittance is not in the state this act needs (409). */
    const val REMITTANCE_STATE = "payments.checkoff_remittance_wrong_status"

    /** Another remittance of the cycle is not finished (409). */
    const val REMITTANCE_WAITING = "payments.checkoff_remittance_waiting"

    /** The cycle has the file already (409). */
    const val REMITTANCE_DUPLICATE = "payments.checkoff_remittance_duplicate"

    /** The receipt is no payment of the cycle's employer (422). */
    const val REMITTANCE_RECEIPT_INVALID = "payments.checkoff_receipt_invalid"

    /** Another remittance explains the payment (409). */
    const val REMITTANCE_RECEIPT_USED = "payments.checkoff_receipt_used"

    /** What stays unpaid is not of the file, or more than it says (422). */
    const val REMITTANCE_UNPAID_INVALID = "payments.checkoff_unpaid_invalid"

    /** The file less what stays unpaid is not the payment (422). */
    const val REMITTANCE_TOTAL = "payments.checkoff_total_mismatch"

    /** The person who marked who stays unpaid may not decide on it (403). */
    const val REMITTANCE_SELF_DECISION = "payments.checkoff_remittance_self_decision"

    /** Only the person who submitted may withdraw (403). */
    const val REMITTANCE_NOT_PROPOSER = "payments.checkoff_remittance_not_proposer"

    /** The month of the cycle is over (409). */
    const val CHECKOFF_PERIOD_OVER = "payments.checkoff_period_over"

    /** Money whose member is not stated cannot be split (422). */
    const val SPLIT_WITHOUT_MEMBER = "payments.split_without_member"

    /** The unidentified money was settled already (409). */
    const val SUSPENSE_STATE = "payments.suspense_wrong_status"

    /** What a resolution states does not fit its kind (422). */
    const val SUSPENSE_CLAIM_INVALID = "payments.suspense_resolution_invalid"

    /** A resolution of the money already waits (409). */
    const val SUSPENSE_WAITING = "payments.suspense_resolution_already_requested"

    /** The resolution was decided already (409). */
    const val SUSPENSE_NOT_PENDING = "payments.suspense_resolution_not_pending"

    /** The requester may not decide on a resolution (403). */
    const val SUSPENSE_SELF_DECISION = "payments.suspense_resolution_self_decision"

    /** Only the requester may withdraw a resolution (403). */
    const val SUSPENSE_NOT_REQUESTER = "payments.suspense_resolution_not_requester"

    /** The mapping sets do not keep unidentified money in one account (409). */
    const val SUSPENSE_NOT_MAPPED = "payments.suspense_not_mapped"

    /** The exception was settled already (409). */
    const val RECONCILIATION_SETTLED = "payments.reconciliation_already_resolved"

    /** The resolution does not fit the exception, or states too much or too little (422). */
    const val RECONCILIATION_RESOLUTION_INVALID = "payments.reconciliation_resolution_invalid"

    /** The settlement account has no such receipt, payout, transfer or payment file (422). */
    const val RECONCILIATION_RECORD_UNKNOWN = "payments.reconciliation_record_unknown"

    /** The record has another amount, or a statement line shows it already (409). */
    const val RECONCILIATION_RECORD_MISMATCH = "payments.reconciliation_record_mismatch"

    /** No standing journal of this id is on the settlement account (422). */
    const val RECONCILIATION_JOURNAL_UNKNOWN = "payments.reconciliation_journal_unknown"

    /** The journal records another amount, a payment, or settled another exception (409). */
    const val RECONCILIATION_JOURNAL_MISMATCH = "payments.reconciliation_journal_mismatch"

    /** What the exception is about still stands (409). */
    const val RECONCILIATION_NOT_REVERSED = "payments.reconciliation_not_reversed"

    /** Whoever had a part in the money does not settle the exception about it (403). */
    const val RECONCILIATION_NOT_INDEPENDENT = "payments.reconciliation_not_independent"

    /** The statement has no lines that wait to be matched (409). */
    const val STATEMENT_NOT_WAITING = "payments.statement_not_waiting"

    /** A vault serves no member. */
    const val TILL_NOT_FOR_MEMBERS = "payments.till_not_for_members"

    /** Cash is given back only in the session that took it, while it is open. */
    const val CASH_SESSION_OVER = "payments.receipt_cash_session_over"

    /** The caller's own limit covers the amount already. */
    const val TELLER_APPROVAL_NOT_NEEDED = "payments.teller_approval_not_needed"

    /** An approval for this payout already waits or is good. */
    const val TELLER_APPROVAL_WAITING = "payments.teller_approval_already_requested"

    /** What was asked names neither a receipt nor a payout as its operation needs. */
    const val TELLER_APPROVAL_INVALID = "payments.teller_approval_invalid"

    /** The tenant has no approval of this id. */
    const val TELLER_APPROVAL_UNKNOWN = "payments.teller_approval_unknown"

    /** No approval of this session covers exactly this act. */
    const val TELLER_APPROVAL_UNUSABLE = "payments.teller_approval_not_usable"

    /** It was decided, used or ended before. */
    const val TELLER_APPROVAL_NOT_PENDING = "payments.teller_approval_not_pending"

    /** The person who asked decides nothing. */
    const val TELLER_APPROVAL_SELF_DECISION = "payments.teller_approval_self_decision"

    /** Only the person who asked takes it back. */
    const val TELLER_APPROVAL_NOT_REQUESTER = "payments.teller_approval_not_requester"

    /** The person who asked for a payout may not approve it. */
    const val PAYOUT_SELF_DECISION = "payments.payout_self_decision"

    /** The accounts named cannot take or draw a cheque (422). */
    const val CHEQUE_ACCOUNT_INVALID = "payments.cheque_account_invalid"

    /** The number of a cheque or the code of its bank has another form (422). */
    const val CHEQUE_NUMBER_INVALID = "payments.cheque_number_invalid"

    /** The date on a cheque is after the business date (422). */
    const val CHEQUE_DATE = "payments.cheque_date_invalid"

    /** What was typed about the drawer is empty or too long (422). */
    const val CHEQUE_DRAWER = "payments.cheque_drawer_invalid"

    /** The cheque is past the act that was asked (409). */
    const val CHEQUE_STATE = "payments.cheque_state_invalid"

    /** The account's cheque of this number was drawn before (409). */
    const val CHEQUE_NUMBER_USED = "payments.cheque_number_already_used"

    /** A carry-forward names one account, suspense item or exception (422). */
    const val CARRY_FORWARD_SUBJECT = "payments.carry_forward_subject_invalid"

    /** It does not stop the day, or its reason was given already (409). */
    const val CARRY_FORWARD_NOT_NEEDED = "payments.carry_forward_not_needed"

    /** A product would not take its money out of the receipts clearing account (#583). */
    const val CUT_OVER_NOT_READY = "payments.cut_over_not_ready"
}
