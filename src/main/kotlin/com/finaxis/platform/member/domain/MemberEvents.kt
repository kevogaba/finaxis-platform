package com.finaxis.platform.member.domain

/**
 * The message events of the register (ADR 0062 "Notification event"), as codes of the
 * notification catalogue: the member module depends on no notification type.
 */
object MemberEvents {
    /** An application was submitted. */
    const val APPLICATION_SUBMITTED = "member.application.submitted"

    /** An application was returned for correction. */
    const val APPLICATION_RETURNED = "member.application.returned"

    /** An application was rejected; the message gives no reason. */
    const val APPLICATION_REJECTED = "member.application.rejected"

    /** An application was approved. */
    const val APPLICATION_APPROVED = "member.application.approved"

    /** A member's phone number changed; sent to the number they held before (decision 40). */
    const val CONTACT_CHANGED = "member.contact.changed"

    /** A confirmation code for a request to agree (#548b). */
    const val ACKNOWLEDGEMENT_REQUESTED = "member.acknowledgement.requested"

    /** The dormancy job made the member dormant. */
    const val DORMANT = "member.dormant"

    /** A suspension was approved. */
    const val SUSPENDED = "member.suspended"

    /** An exit was requested; a dead member is sent nothing. */
    const val EXIT_REQUESTED = "member.exit.requested"

    /** An exit completed; a dead member is sent nothing. */
    const val EXITED = "member.exited"

    /** A member died; each nominee is told. */
    const val DECEASED_NOMINEE = "member.deceased.nominee"

    /** The applicant was admitted; the message gives the member number. */
    const val ADMITTED = "member.admitted"

    /** A KYC review, or a record that evidences identity, falls due; the message gives the date. */
    const val KYC_DUE = "member.kyc.due"

    /** It has passed. */
    const val KYC_EXPIRED = "member.kyc.expired"
}
