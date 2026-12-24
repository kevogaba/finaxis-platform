package com.finaxis.platform.member.domain

/**
 * The message events of an application (ADR 0062 "Notification event"), as codes of the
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
}
