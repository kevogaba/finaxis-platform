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

    /**
     * [isActive] with the branch row held `FOR SHARE` to the end of the transaction, so that a
     * suspension committing meanwhile waits, or aborts a `SERIALIZABLE` caller that is to retry.
     */
    fun lockIsActive(
        organisationId: UUID,
        branchId: UUID,
    ): Boolean?
}
