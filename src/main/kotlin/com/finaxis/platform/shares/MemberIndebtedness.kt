package com.finaxis.platform.shares

import java.util.UUID

/**
 * Whether a member owes the society, which stops them transferring shares (ADR 0064 D8). Every
 * module that lends to members implements it; while none does, nobody is indebted.
 */
fun interface MemberIndebtedness {
    /** Whether [memberId] owes anything, read in the caller's transaction. */
    fun isIndebted(
        organisationId: UUID,
        memberId: UUID,
    ): Boolean
}
