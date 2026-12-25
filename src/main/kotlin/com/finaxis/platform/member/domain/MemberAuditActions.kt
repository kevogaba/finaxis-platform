package com.finaxis.platform.member.domain

/** The audit actions of the member register, one per business act (ADR 0062). */
object MemberAuditActions {
    /** A draft member was captured. */
    const val CAPTURE = "member.capture"

    /** A legacy member file was uploaded. */
    const val IMPORT_UPLOAD = "member.import_upload"

    /** An import was taken back by its author. */
    const val IMPORT_WITHDRAW = "member.import_withdraw"

    /** An import was refused by a checker. */
    const val IMPORT_REJECT = "member.import_reject"

    /** An import was approved by a checker. */
    const val IMPORT_APPROVE = "member.import_approve"

    /** An approved import was applied to the register, or refused by its last check. */
    const val IMPORT_APPLY = "member.import_apply"

    /** A draft member was amended, or an amendment by another person was refused. */
    const val AMEND = "member.amend"

    /** A draft application was submitted, or that was refused. */
    const val SUBMIT = "member.submit"

    /** The identity checks of a submitted application were completed, or that was refused. */
    const val COMPLETE_VERIFICATION = "member.complete_verification"

    /** A submitted or reviewed application was returned to its author, or that was refused. */
    const val RETURN = "member.return"

    /** A reviewed application was rejected, or that was refused. */
    const val REJECT = "member.reject"

    /** A reviewed application was approved, or that was refused. */
    const val APPROVE = "member.approve"

    /** An approved applicant was admitted, or that was refused. */
    const val ADMIT = "member.admit"

    /** A draft or approved application was withdrawn. */
    const val WITHDRAW = "member.withdraw"

    /** A draft member's identifiers were replaced, or that was refused to another person. */
    const val IDENTIFIERS_REPLACE = "member.identifiers_replace"

    /** A member identifier was checked, or a check was refused. */
    const val IDENTIFIER_VERIFY = "member.identifier_verify"

    /** The register was searched by identifier; an audited read (#537). */
    const val IDENTIFIER_SEARCH = "member.identifier_search"

    /** A draft member's related parties were replaced, or that was refused to another person. */
    const val RELATED_PARTIES_REPLACE = "member.related_parties_replace"

    /** A draft member's employments were replaced, or that was refused. */
    const val EMPLOYMENTS_REPLACE = "member.employments_replace"

    /** A document was added to a draft member, or that was refused to another person. */
    const val DOCUMENT_UPLOAD = "member.document_upload"

    /** A draft member's document was changed, or that was refused to another person. */
    const val DOCUMENT_UPDATE = "member.document_update"

    /** A draft member's document was removed, or that was refused to another person. */
    const val DOCUMENT_REMOVE = "member.document_remove"

    /** A change to an admitted member was proposed, or a proposal was refused. */
    const val CHANGE_PROPOSE = "member.change_propose"

    /** A proposed change was withdrawn, or a withdrawal was refused. */
    const val CHANGE_WITHDRAW = "member.change_withdraw"

    /** A proposed change was rejected, or a rejection was refused. */
    const val CHANGE_REJECT = "member.change_reject"

    /** A proposed change was approved and applied, or an approval was refused. */
    const val CHANGE_APPROVE = "member.change_approve"

    /** A file was attached to a proposed change, or that was refused. */
    const val CHANGE_DOCUMENT_UPLOAD = "member.change_document_upload"

    /** A file was taken off a proposed change, or that was refused. */
    const val CHANGE_DOCUMENT_REMOVE = "member.change_document_remove"

    /** A document other than the photo or signature was opened; the other audited read. */
    const val DOCUMENT_VIEW = "member.document_view"

    /** An employer was registered, awaiting a second person. */
    const val EMPLOYER_CREATE = "employer.create"

    /** A change of an employer's name or check-off code was proposed. */
    const val EMPLOYER_CHANGE = "employer.change"

    /** An employer's deactivation was proposed. */
    const val EMPLOYER_DEACTIVATE = "employer.deactivate"

    /** An employer's reactivation was proposed. */
    const val EMPLOYER_REACTIVATE = "employer.reactivate"

    /** A proposal on an employer was withdrawn, or a withdrawal was refused. */
    const val EMPLOYER_WITHDRAW = "employer.withdraw"

    /** An employer or a change of one was approved, or an approval was refused. */
    const val EMPLOYER_APPROVE = "employer.approve"

    /** An employer or a change of one was rejected, or a rejection was refused. */
    const val EMPLOYER_REJECT = "employer.reject"

    /** A draft member's signatories were replaced, or that was refused to another person. */
    const val SIGNATORIES_REPLACE = "member.signatories_replace"

    /** A consent, a refusal or a withdrawal was recorded. */
    const val CONSENT_RECORD = "member.consent_record"

    /** A data-subject request was recorded. */
    const val REQUEST_OPEN = "data_subject_request.open"

    /** A data-subject request was answered. */
    const val REQUEST_COMPLETE = "data_subject_request.complete"

    /** A data-subject request was refused. */
    const val REQUEST_REFUSE = "data_subject_request.refuse"

    /** A member's personal data was erased, or the erasure was refused. */
    const val ERASE = "member.erase"

    /** A member's personal data was exported for an access request. */
    const val DATA_EXPORT = "member.data_export"

    /** A KYC review was submitted. */
    const val KYC_REVIEW_SUBMIT = "member.kyc_review_submit"

    /** A submitted KYC review was taken back, or that was refused. */
    const val KYC_REVIEW_WITHDRAW = "member.kyc_review_withdraw"

    /** A KYC review was approved, or an approval was refused. */
    const val KYC_REVIEW_APPROVE = "member.kyc_review_approve"

    /** A KYC review was returned, or a return was refused. */
    const val KYC_REVIEW_RETURN = "member.kyc_review_return"

    /** A suspension, lifting or reactivation was proposed. */
    const val STATUS_REQUEST = "member.status_request"

    /** A proposed status change was withdrawn, or a withdrawal was refused. */
    const val STATUS_WITHDRAW = "member.status_withdraw"

    /** A proposed status change was rejected, or a rejection was refused. */
    const val STATUS_REJECT = "member.status_reject"

    /** A status change was approved and applied, or an approval was refused. */
    const val STATUS_APPROVE = "member.status_approve"

    /** The dormancy job made a member dormant. */
    const val DORMANCY_MARK = "member.dormancy_mark"

    /** An exit was requested. */
    const val EXIT_REQUEST = "member.exit_request"

    /** The resolution reference of an expulsion was stated. */
    const val EXIT_RESOLUTION = "member.exit_resolution"

    /** An exit was cancelled, or that was refused. */
    const val EXIT_WITHDRAW = "member.exit_withdraw"

    /** The cancellation of an exit that had taken effect was asked for. */
    const val EXIT_WITHDRAW_REQUEST = "member.exit_withdraw_request"

    /** A waiting cancellation of an exit was refused, or a refusal of it was refused. */
    const val EXIT_WITHDRAW_REJECT = "member.exit_withdraw_reject"

    /** A waiting cancellation of an exit was taken back, or that was refused. */
    const val EXIT_WITHDRAW_CANCEL = "member.exit_withdraw_cancel"

    /** An exit was completed, or that was refused. */
    const val EXIT_COMPLETE = "member.exit_complete"

    /** A by-law version was proposed. */
    const val BYLAW_PROPOSE = "bylaw.propose"

    /** A by-law version was approved, or an approval was refused. */
    const val BYLAW_APPROVE = "bylaw.approve"

    /** A by-law version was rejected, or a rejection was refused. */
    const val BYLAW_REJECT = "bylaw.reject"

    /** A by-law version was withdrawn, or a withdrawal was refused. */
    const val BYLAW_WITHDRAW = "bylaw.withdraw"

    /** A product asked a member to agree to something. */
    const val ACKNOWLEDGEMENT_REQUEST = "member.acknowledgement_request"

    /** A signed form was uploaded for a request. */
    const val ACKNOWLEDGEMENT_FORM_RECORD = "member.acknowledgement_form_record"

    /** Another confirmation code was asked for. */
    const val ACKNOWLEDGEMENT_CODE_SEND = "member.acknowledgement_code_send"

    /** A member's agreement was confirmed, or a confirmation was refused. */
    const val ACKNOWLEDGEMENT_CONFIRM = "member.acknowledgement_confirm"

    /** A signed form was sent back by its checker. */
    const val ACKNOWLEDGEMENT_FORM_RETURN = "member.acknowledgement_form_return"

    /** A member declined. */
    const val ACKNOWLEDGEMENT_DECLINE = "member.acknowledgement_decline"

    /** A request was withdrawn. */
    const val ACKNOWLEDGEMENT_CANCEL = "member.acknowledgement_cancel"
}
