package com.finaxis.platform.member.domain

/** The member module's permission codes (`V76`, block `43000000-`). */
object MemberPermissions {
    /** Reads members (`LOW`, `VIEW`). */
    const val VIEW = "member.view"

    /** Captures and amends an application (`MEDIUM`, `MUTATION`). */
    const val CAPTURE = "member.capture"

    /** Approves, returns or rejects an application (`HIGH`, `MUTATION`); first caller #543. */
    const val APPROVE = "member.approve"
}
