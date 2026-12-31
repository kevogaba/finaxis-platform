package com.finaxis.platform.lending

import java.util.UUID

/**
 * Lending-owned port for permission-code authorization, implemented by the identity module. A
 * check of a mutation code also requires the view codes the catalogue pairs with it (ADR 0030
 * decision 4), and a refusal is a
 * [com.finaxis.platform.common.application.MissingPermissionException].
 */
interface LendingPermissionGuard {
    /** Requires [actorId] to hold [permissionCode] tenant-wide in [organisationId]. */
    fun requireTenantPermission(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    )

    /** The branches where [actorId] holds the view [permissionCode]; refuses a holder of none. */
    fun branchVisibility(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ): LendingBranchVisibility

    /**
     * The branches where [actorId] holds the mutation [permissionCode] and its views; refuses a
     * holder of none, naming the code.
     */
    fun mutationBranchVisibility(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ): LendingBranchVisibility
}
