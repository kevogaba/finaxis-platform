package com.finaxis.platform.member

import java.util.UUID

/** The code and name of a branch. */
data class MemberBranch(
    val code: String,
    val name: String,
)

/** What the member register needs to know of a branch, implemented where branches live. */
interface MemberBranchLookup {
    /**
     * Whether [branchId] of [organisationId] is `ACTIVE`; null when the tenant has no such
     * branch.
     */
    fun isActive(
        organisationId: UUID,
        branchId: UUID,
    ): Boolean?

    /** The code and name of each of [branchIds] that is a branch of [organisationId]. */
    fun describe(
        organisationId: UUID,
        branchIds: Set<UUID>,
    ): Map<UUID, MemberBranch>
}
