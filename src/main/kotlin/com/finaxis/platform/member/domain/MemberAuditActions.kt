package com.finaxis.platform.member.domain

/** The audit actions of the member register, one per business act (ADR 0062). */
object MemberAuditActions {
    /** A draft member was captured. */
    const val CAPTURE = "member.capture"

    /** A draft member was amended, or an amendment by another person was refused. */
    const val AMEND = "member.amend"

    /** A draft member's identifiers were replaced, or that was refused to another person. */
    const val IDENTIFIERS_REPLACE = "member.identifiers_replace"

    /** A member identifier was checked, or a check was refused. */
    const val IDENTIFIER_VERIFY = "member.identifier_verify"

    /** The register was searched by identifier; the one audited read (#537). */
    const val IDENTIFIER_SEARCH = "member.identifier_search"

    /** A draft member's related parties were replaced, or that was refused to another person. */
    const val RELATED_PARTIES_REPLACE = "member.related_parties_replace"

    /** A by-law version was proposed. */
    const val BYLAW_PROPOSE = "bylaw.propose"

    /** A by-law version was approved, or an approval was refused. */
    const val BYLAW_APPROVE = "bylaw.approve"

    /** A by-law version was rejected, or a rejection was refused. */
    const val BYLAW_REJECT = "bylaw.reject"

    /** A by-law version was withdrawn, or a withdrawal was refused. */
    const val BYLAW_WITHDRAW = "bylaw.withdraw"
}
