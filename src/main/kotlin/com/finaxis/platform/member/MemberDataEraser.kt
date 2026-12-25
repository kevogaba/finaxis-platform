package com.finaxis.platform.member

import java.util.UUID

/**
 * Removes the personal data one store holds of a member (ADR 0062 P15). Each table that holds any,
 * in this module or another's, implements it, or its rows outlive an erasure. It joins the
 * caller's transaction, which holds the member row.
 */
fun interface MemberDataEraser {
    /** Pseudonymises the member's rows. */
    fun erase(
        organisationId: UUID,
        memberId: UUID,
        actorId: UUID,
    )
}
