package com.finaxis.platform.member.domain

/** The member module's permission codes (`V76`, `V77` and `V82`, block `43000000-`). */
object MemberPermissions {
    /** Reads members (`LOW`, `VIEW`). */
    const val VIEW = "member.view"

    /** Captures and amends an application (`MEDIUM`, `MUTATION`). */
    const val CAPTURE = "member.capture"

    /** Approves, returns or rejects an application (`HIGH`, `MUTATION`); first caller #543. */
    const val APPROVE = "member.approve"

    /** Records an identity check (`MEDIUM`, `MUTATION`, `V82`). */
    const val IDENTITY_VERIFY = "member_identity.verify"

    /** Reads by-law versions (`LOW`, `VIEW`, `V77`). */
    const val BYLAW_VIEW = "bylaw.view"

    /** Proposes and withdraws a by-law version (`HIGH`, `MUTATION`). */
    const val BYLAW_PROPOSE = "bylaw.propose"

    /** Approves or rejects a by-law version another person proposed (`HIGH`, `MUTATION`). */
    const val BYLAW_APPROVE = "bylaw.approve"
}
