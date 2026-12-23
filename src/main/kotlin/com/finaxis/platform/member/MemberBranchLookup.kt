package com.finaxis.platform.member

import java.util.UUID

/** What the member register needs to know of a branch, implemented where branches live. */
fun interface MemberBranchLookup {
    /**
     * Whether [branchId] of [organisationId] is `ACTIVE`; null when the tenant has no such
     * branch.
     */
    fun isActive(
        organisationId: UUID,
        branchId: UUID,
    ): Boolean?
}
