package com.finaxis.platform.member

import java.util.UUID

/**
 * Member-owned port for permission-code authorization, implemented by the identity module
 * (ADR 0062 P14). As on the other module ports, a check of a mutation code also requires the view
 * codes the catalogue pairs with it, at the same scope (ADR 0030 decision 4), and a refusal is a
 * [com.finaxis.platform.common.application.MissingPermissionException] naming the first missing
 * code.
 */
interface MemberPermissionGuard {
    /** Requires [actorId] to hold [permissionCode] tenant-wide in [organisationId]. */
    fun requireTenantPermission(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    )

    /**
     * Requires [actorId] to hold [permissionCode] at [branchId]: a tenant-wide grant, or a grant
     * on that branch while it is `ACTIVE` (#242).
     */
    fun requireBranchPermission(
        actorId: UUID,
        organisationId: UUID,
        branchId: UUID,
        permissionCode: String,
    )

    /**
     * Where [actorId] holds [permissionCode] in [organisationId], without requiring its views and
     * without refusing.
     */
    fun branchVisibility(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ): MemberBranchVisibility

    /**
     * Where [actorId] may perform the mutation [permissionCode]: the mutation code and each view
     * it requires, intersected. Refuses, naming the code, when one is held nowhere. The first
     * half of the authorised combined lookup of a route that names only a member id.
     */
    fun mutationBranchVisibility(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ): MemberBranchVisibility
}

/** Where a caller holds a permission: the whole tenant, or exactly some branches. */
sealed interface MemberBranchVisibility {
    /** The branch ids a query is restricted to, or null for every branch. */
    val restriction: Set<UUID>?

    /** True when the caller holds the permission nowhere. */
    val isNone: Boolean
        get() = restriction?.isEmpty() == true

    /** A tenant-wide grant: every branch of the organisation is visible. */
    data object TenantWide : MemberBranchVisibility {
        override val restriction: Set<UUID>? = null
    }

    /** Branch-scope grants only: exactly [branchIds] (all `ACTIVE`) are visible. */
    data class Branches(
        val branchIds: Set<UUID>,
    ) : MemberBranchVisibility {
        override val restriction: Set<UUID> = branchIds
    }
}
