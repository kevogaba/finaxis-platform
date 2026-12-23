package com.finaxis.platform.member.domain

/** The audit actions of the member register, one per business act (ADR 0062). */
object MemberAuditActions {
    /** A draft member was captured. */
    const val CAPTURE = "member.capture"

    /** A draft member was amended, or an amendment by another person was refused. */
    const val AMEND = "member.amend"
}
