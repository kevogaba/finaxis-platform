package com.finaxis.platform.member.domain

/** The audit actions of the member register, one per business act (ADR 0062). */
object MemberAuditActions {
    /** A draft member was captured. */
    const val CAPTURE = "member.capture"

    /** A draft member was amended, or an amendment by another person was refused. */
    const val AMEND = "member.amend"

    /** A by-law version was proposed. */
    const val BYLAW_PROPOSE = "bylaw.propose"

    /** A by-law version was approved, or an approval was refused. */
    const val BYLAW_APPROVE = "bylaw.approve"

    /** A by-law version was rejected, or a rejection was refused. */
    const val BYLAW_REJECT = "bylaw.reject"

    /** A by-law version was withdrawn, or a withdrawal was refused. */
    const val BYLAW_WITHDRAW = "bylaw.withdraw"
}
