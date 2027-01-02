package com.finaxis.platform.member.application

/** The stable error codes of the member register. */
object MemberErrors {
    /** The by-laws do not admit this kind of member. */
    const val MEMBER_TYPE_NOT_ALLOWED = "member.member_type_not_allowed"

    /** A person stated for an entity, or a name for an individual, or either missing. */
    const val DETAILS_NOT_FOR_TYPE = "member.details_not_for_type"

    /** A name or a role of white space only. */
    const val TEXT_BLANK = "member.text_blank"

    /** An individual holds no signatories. */
    const val SIGNATORIES_NOT_ALLOWED = "member.signatories_not_allowed"

    /** A signatory stated twice. */
    const val SIGNATORY_REPEATED = "member.signatory_repeated"

    /** A signatory who is not an individual member of the tenant. */
    const val SIGNATORY_NOT_ELIGIBLE = "member.signatory_not_eligible"

    /** A signatory who is not `ACTIVE` at submission or admission. */
    const val SIGNATORY_NOT_ACTIVE = "member.signatory_not_active"

    /** Too few signatories for the mandate rule. */
    const val SIGNATORIES_INSUFFICIENT = "member.signatories_insufficient"

    /** No mandate rule on a joint, group or company member. */
    const val MANDATE_RULE_MISSING = "member.mandate_rule_missing"

    /** A group or company without the identifiers its pack asks. */
    const val ENTITY_IDENTIFIERS_MISSING = "member.entity_identifiers_missing"

    /** The home branch is not a branch of the tenant in `ACTIVE`. */
    const val HOME_BRANCH_NOT_ACTIVE = "member.home_branch_not_active"

    /** The language is not one the tenant's regulatory pack supports. */
    const val LANGUAGE_NOT_SUPPORTED = "member.language_not_supported"

    /** The tenant has no business date to read the pack at. */
    const val BUSINESS_DATE_MISSING = "member.business_date_missing"

    /** Two addresses of one type. */
    const val DUPLICATE_ADDRESS_TYPE = "member.duplicate_address_type"

    /** The names together exceed the display name. */
    const val DISPLAY_NAME_TOO_LONG = "member.display_name_too_long"

    /** Only the author amends a draft. */
    const val NOT_AUTHOR = "member.not_author"

    /** Only a draft is amended. */
    const val NOT_DRAFT = "member.not_draft"

    /** The member changed since the caller read it. */
    const val STALE = "member.stale"

    /** A value without the general shape of its type. */
    const val IDENTIFIER_INVALID = "member.identifier_invalid"

    /** Two identifiers of one type. */
    const val IDENTIFIER_TYPE_REPEATED = "member.identifier_type_repeated"

    /** A type this kind of member does not hold. */
    const val IDENTIFIER_TYPE_NOT_ALLOWED = "member.identifier_type_not_allowed"

    /** An expiry date on a type that does not expire. */
    const val IDENTIFIER_EXPIRY_NOT_ALLOWED = "member.identifier_expiry_not_allowed"

    /** The captor or a submitter checks their own application. */
    const val VERIFIER_IS_MAKER = "member.verifier_is_maker"

    /** Only a submitted member's identity is checked. */
    const val NOT_SUBMITTED = "member.not_submitted"

    /** A phone number or email address is not checked against a document. */
    const val IDENTIFIER_NOT_VERIFIABLE = "member.identifier_not_verifiable"

    /** A document that does not prove this kind of identifier. */
    const val DOCUMENT_NOT_MATCHING = "member.document_not_matching"

    /** `VERIFIED` without the number typed from the document. */
    const val DOCUMENT_NUMBER_REQUIRED = "member.document_number_required"

    /** A return, rejection or withdrawal with a reason that shows nothing (422). */
    const val REASON_REQUIRED = "member.reason_required"

    /** The number typed is not the one recorded. */
    const val IDENTIFIER_MISMATCH = "member.identifier_mismatch"

    /** A nominee without a contact, a share or a date of birth. */
    const val NOMINEE_INCOMPLETE = "member.nominee_incomplete"

    /** A share for someone who is not a nominee. */
    const val ALLOCATION_NOT_ALLOWED = "member.allocation_not_allowed"

    /** A share outside 0.01 to 100.00, or with more than two decimals. */
    const val ALLOCATION_INVALID = "member.allocation_invalid"

    /** The nominees' shares total more than 100.00. */
    const val ALLOCATION_EXCEEDED = "member.allocation_exceeded"

    /** A nominee under 18 without a guardian. */
    const val GUARDIAN_REQUIRED = "member.guardian_required"

    /** A guardian's name without a contact, or the reverse. */
    const val GUARDIAN_INCOMPLETE = "member.guardian_incomplete"

    /** An identification type without a number, or the reverse. */
    const val IDENTIFICATION_INCOMPLETE = "member.identification_incomplete"

    /** An identification number without the general shape of its document. */
    const val IDENTIFICATION_INVALID = "member.identification_invalid"

    /** A related party's contact that can only be a phone number, and is not a valid one. */
    const val RELATED_PARTY_CONTACT_INVALID = "member.related_party_contact_invalid"

    /** An individual with no next of kin, at submission. */
    const val NEXT_OF_KIN_REQUIRED = "member.next_of_kin_required"

    /** Nominees whose shares do not total 100.00, at submission. */
    const val ALLOCATION_INCOMPLETE = "member.allocation_incomplete"

    /** A kind of member that has no employment. */
    const val EMPLOYMENT_NOT_ALLOWED = "member.employment_not_allowed"

    /** An employment ends before it starts, or a date is outside years 1 to 9999. */
    const val EMPLOYMENT_PERIOD_INVALID = "member.employment_period_invalid"

    /** Two periods of one employer overlap. */
    const val EMPLOYMENT_PERIODS_OVERLAP = "member.employment_periods_overlap"

    /** The employer is unknown, not yet approved or inactive. */
    const val EMPLOYMENT_EMPLOYER_UNAVAILABLE = "member.employment_employer_unavailable"

    /** A payroll number without the general shape of one. */
    const val PAYROLL_NUMBER_INVALID = "member.payroll_number_invalid"

    /** Another open employment of the employer holds the payroll number. */
    const val PAYROLL_NUMBER_DUPLICATE = "member.payroll_number_duplicate"

    /** A consent channel on a purpose that has none. */
    const val CONSENT_CHANNEL_NOT_ALLOWED = "member.consent_channel_not_allowed"

    /** A consent wording version that is not a short code. */
    const val CONSENT_WORDING_INVALID = "member.consent_wording_invalid"

    /** The member's personal data has been erased. */
    const val ERASED = "member.erased"

    /** A receipt date after the business date. */
    const val RECEIVED_ON_INVALID = "data_subject_request.received_on_invalid"

    /** No pack states the response period, so the officer states the date. */
    const val DUE_DATE_REQUIRED = "data_subject_request.due_date_required"

    /** The pack states the response period; the date is not the client's. */
    const val DUE_DATE_SET_BY_PACK = "data_subject_request.due_date_set_by_pack"

    /** A due date before the receipt date. */
    const val DUE_DATE_INVALID = "data_subject_request.due_date_invalid"

    /** A kind the system opens itself. */
    const val REQUEST_KIND_NOT_ALLOWED = "data_subject_request.kind_not_allowed"

    /** The request is answered already. */
    const val REQUEST_NOT_OPEN = "data_subject_request.not_open"

    /** An erasure is answered by approval or refusal, and nothing else is approved. */
    const val REQUEST_WRONG_KIND = "data_subject_request.wrong_kind"

    /** The person who recorded an erasure request approves it. */
    const val APPROVER_IS_REQUESTER = "data_subject_request.approver_is_requester"

    /** The approver of an erasure retyped something else than the member's number or name. */
    const val ERASURE_CONFIRMATION_MISMATCH = "member.erasure_confirmation_mismatch"

    /** A refusal with no reason, or one too long. */
    const val REFUSAL_REASON_INVALID = "data_subject_request.reason_invalid"

    /** Another member holds the value live. */
    const val IDENTIFIER_DUPLICATE = "member.identifier_duplicate"

    /** The captor or a submitter decides their own application. */
    const val CHECKER_IS_MAKER = "member.checker_is_maker"

    /** Only an application under review is approved or rejected. */
    const val NOT_UNDER_REVIEW = "member.not_under_review"

    /** Only a submitted or reviewed application is returned. */
    const val NOT_RETURNABLE = "member.not_returnable"

    /** Only an approved application is admitted. */
    const val NOT_APPROVED = "member.not_approved"

    /**
     * The officer admitting a member who pays a fee is not working in the member's home branch,
     * which the journal is posted to (#544).
     */
    const val ADMISSION_BRANCH_NOT_SELECTED = "member.admission_branch_not_selected"

    /** The entrance fee is not in the organisation's functional currency. */
    const val ADMISSION_FEE_CURRENCY = "member.admission_fee_currency"

    /** The fee is paid through receipts and not enough is held for the applicant (#583). */
    const val ADMISSION_FEE_NOT_HELD = "member.admission_fee_not_held"

    /** The receipt that paid the entrance fee of an admitted member cannot be undone (#583). */
    const val ADMISSION_FEE_FINAL = "member.admission_fee_final"

    /** Payments come through receipts, but the fee's posting rule debits another account. */
    const val ADMISSION_FEE_NOT_CLEARED = "member.admission_fee_not_cleared"

    /** A fee is due and the current proof of payment has no payment reference. */
    const val PAYMENT_REFERENCE_MISSING = "member.payment_reference_missing"

    /** Only a draft or approved application is withdrawn. */
    const val NOT_WITHDRAWABLE = "member.not_withdrawable"

    /** An imported member who is leaving or has left is not verified (#549). */
    const val VERIFICATION_NOT_OPEN = "member.verification_not_open"

    /** An imported member's verified number is changed by a member change, not checked again. */
    const val IDENTIFIER_ALREADY_VERIFIED = "member.identifier_already_verified"

    /** An identifier a document proves is not verified. */
    const val IDENTIFIER_NOT_VERIFIED = "member.identifier_not_verified"

    /** A kind of document that is not added to an application. */
    const val DOCUMENT_TYPE_NOT_ALLOWED = "member.document_type_not_allowed"

    /** The member holds as many current documents of the type as it may. */
    const val DOCUMENT_LIMIT_REACHED = "member.document_limit_reached"

    /** A file said to replace something that is not a current document of its type. */
    const val DOCUMENT_REPLACEMENT_INVALID = "member.document_replacement_invalid"

    /** An expiry date outside years 1 to 9999. */
    const val DOCUMENT_EXPIRY_INVALID = "member.document_expiry_invalid"

    /** A payment reference on a document that is not a proof of payment. */
    const val PAYMENT_REFERENCE_NOT_ALLOWED = "member.payment_reference_not_allowed"

    /** Only an active, dormant, suspended or exiting member is changed. */
    const val CHANGE_NOT_ALLOWED = "member.change_not_allowed"

    /** The member already has a pending change. */
    const val CHANGE_PENDING = "member.change_pending"

    /** A change that states nothing, or a section equal to what the member holds. */
    const val CHANGE_EMPTY = "member.change_empty"

    /** A change keeps an entry the member does not hold in that section, or keeps one twice. */
    const val KEPT_ENTRY_UNKNOWN = "member.kept_entry_unknown"

    /** The entries a change states and keeps are more than one section holds. */
    const val TOO_MANY_ENTRIES = "member.too_many_entries"

    /** The old and new values of a change exceed what one record holds. */
    const val CHANGE_TOO_LARGE = "member.change_too_large"

    /** The change is decided or withdrawn already. */
    const val CHANGE_NOT_PENDING = "member.change_not_pending"

    /** The change was written since the caller read it. */
    const val CHANGE_STALE = "member.change_stale"

    /** An approval without a number the approver must type again. */
    const val CONFIRMATION_REQUIRED = "member.confirmation_required"

    /** A typed number that is not the one the change holds. */
    const val CONFIRMATION_MISMATCH = "member.confirmation_mismatch"

    /** A typed number for something the change does not write, or typed twice. */
    const val CONFIRMATION_NOT_EXPECTED = "member.confirmation_not_expected"

    /** Only the proposer attaches files to a change and withdraws it. */
    const val CHANGE_NOT_PROPOSER = "member.change_not_proposer"

    /** The proposer decides their own change. */
    const val CHANGE_CHECKER_IS_PROPOSER = "member.change_checker_is_proposer"

    /** A file for a change that did not declare documents. */
    const val CHANGE_DOCUMENTS_NOT_DECLARED = "member.change_documents_not_declared"

    /** A payment reference that is blank, too long or holds a control character. */
    const val PAYMENT_REFERENCE_INVALID = "member.payment_reference_invalid"

    /** A KYC review is submitted or approved only for an active, dormant or suspended member. */
    const val KYC_REVIEW_NOT_ALLOWED = "member.kyc_review_not_allowed"

    /** Only a review that is due is submitted. */
    const val KYC_REVIEW_NOT_DUE = "member.kyc_review_not_due"

    /** Only a submitted review is withdrawn, approved or returned. */
    const val KYC_REVIEW_NOT_PENDING = "member.kyc_review_not_pending"

    /** The review was written since the caller read it. */
    const val KYC_REVIEW_STALE = "member.kyc_review_stale"

    /** Only the submitter withdraws a review. */
    const val KYC_REVIEW_NOT_SUBMITTER = "member.kyc_review_not_submitter"

    /** The submitter decides their own review. */
    const val KYC_REVIEW_CHECKER_IS_SUBMITTER = "member.kyc_review_checker_is_submitter"

    /** The member's state does not allow the status change asked. */
    const val STATUS_CHANGE_NOT_ALLOWED = "member.status_request_not_allowed"

    /** A status change of the member already waits for a second person. */
    const val STATUS_REQUEST_PENDING = "member.status_request_pending"

    /** The status change is no longer pending. */
    const val STATUS_REQUEST_NOT_PENDING = "member.status_request_not_pending"

    /** The status change was written since it was read. */
    const val STATUS_REQUEST_STALE = "member.status_request_stale"

    /** Only whoever asked withdraws a status change. */
    const val STATUS_REQUEST_NOT_REQUESTER = "member.status_request_not_requester"

    /** A status change is decided by a second person. */
    const val STATUS_CHECKER_IS_REQUESTER = "member.status_checker_is_requester"

    /** Only an active, dormant or suspended member leaves. */
    const val EXIT_NOT_ALLOWED = "member.exit_not_allowed"
    const val EXIT_KIND_NOT_ALLOWED = "member.exit_kind_not_allowed"
    const val EXIT_NOTICE_DATE_INVALID = "member.exit_notice_date_invalid"
    const val EXIT_RESOLUTION_INVALID = "member.exit_resolution_invalid"
    const val EXIT_EVIDENCE_NOT_ALLOWED = "member.exit_evidence_not_allowed"
    const val EXIT_NOT_PENDING = "member.exit_not_pending"
    const val EXIT_STALE = "member.exit_stale"
    const val EXIT_WITHDRAWAL_PENDING = "member.exit_withdrawal_pending"
    const val EXIT_WITHDRAWAL_NOT_PENDING = "member.exit_withdrawal_not_pending"
    const val EXIT_WITHDRAWAL_NOT_REQUESTER = "member.exit_withdrawal_not_requester"
    const val EXIT_CHECKER_IS_REQUESTER = "member.exit_checker_is_requester"

    /** An exit whose notice period has not ended. */
    const val EXIT_NOTICE_NOT_ENDED = "member.exit_notice_not_ended"

    /** An exit that lacks its evidence. */
    const val EXIT_EVIDENCE_MISSING = "member.exit_evidence_missing"

    /** A product still holds something of the member. */
    const val EXIT_NOT_CLEARED = "member.exit_not_cleared"

    /** The member may not guarantee; the eligibility read names why. */
    const val GUARANTOR_NOT_ELIGIBLE = "member.guarantor_not_eligible"

    /** A request for the same purpose and subject is pending. */
    const val ACKNOWLEDGEMENT_PENDING = "member.acknowledgement_pending"

    /** The product that asked has a reason of its own against the member's answer. */
    const val ACKNOWLEDGEMENT_NOT_POSSIBLE = "member.acknowledgement_not_possible"

    /** Only a pending request is answered, withdrawn or given a form. */
    const val ACKNOWLEDGEMENT_NOT_PENDING = "member.acknowledgement_not_pending"

    /** The request expired before the act. */
    const val ACKNOWLEDGEMENT_EXPIRED = "member.acknowledgement_expired"

    /** The request was written since the caller read it. */
    const val ACKNOWLEDGEMENT_STALE = "member.acknowledgement_stale"

    /** A signed form already waits for a second person. */
    const val ACKNOWLEDGEMENT_FORM_WAITING = "member.acknowledgement_form_waiting"

    /** No signed form waits for a second person. */
    const val ACKNOWLEDGEMENT_NO_FORM = "member.acknowledgement_no_form"

    /** Whoever recorded the form confirms it. */
    const val ACKNOWLEDGEMENT_CHECKER_IS_RECORDER = "member.acknowledgement_checker_is_recorder"

    /** No text message can reach the member, so a signed form is the way. */
    const val ACKNOWLEDGEMENT_SMS_UNAVAILABLE = "member.acknowledgement_sms_unavailable"

    /** Every code of the request has been sent. */
    const val ACKNOWLEDGEMENT_CODE_LIMIT = "member.acknowledgement_code_limit"

    /** No code waits to be typed in. */
    const val ACKNOWLEDGEMENT_NO_CODE = "member.acknowledgement_no_code"

    /** The code's 15 minutes have passed. */
    const val ACKNOWLEDGEMENT_CODE_EXPIRED = "member.acknowledgement_code_expired"

    /** The code takes no more tries. */
    const val ACKNOWLEDGEMENT_CODE_EXHAUSTED = "member.acknowledgement_code_exhausted"

    /** The code typed is not the one sent. */
    const val ACKNOWLEDGEMENT_CODE_WRONG = "member.acknowledgement_code_wrong"

    /** A request that does not expire in the future. */
    const val ACKNOWLEDGEMENT_EXPIRY_INVALID = "member.acknowledgement_expiry_invalid"

    /** The society already has an import that is not finished. */
    const val IMPORT_ALREADY_OPEN = "member.import_already_open"

    /** The import was decided or written since it was read. */
    const val IMPORT_STALE = "member.import_stale"

    /** The import is not in a state the act starts from. */
    const val IMPORT_NOT_OPEN = "member.import_not_open"

    /** Only whoever uploaded the file may withdraw it. */
    const val IMPORT_NOT_AUTHOR = "member.import_not_author"

    /** Whoever uploaded the file may not decide on it. */
    const val IMPORT_CHECKER_IS_AUTHOR = "member.import_checker_is_author"

    /** The dry run has not finished, so there is no report yet. */
    const val IMPORT_NOT_VALIDATED = "member.import_not_validated"
}
