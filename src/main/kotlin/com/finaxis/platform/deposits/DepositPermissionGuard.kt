package com.finaxis.platform.deposits

import java.util.UUID

/**
 * Deposits-owned port for permission-code authorization, implemented by the identity module. A
 * check of a mutation code also requires the view codes the catalogue pairs with it (ADR 0030
 * decision 4), and a refusal is a
 * [com.finaxis.platform.common.application.MissingPermissionException].
 */
interface DepositPermissionGuard {
    /** Requires [actorId] to hold [permissionCode] tenant-wide in [organisationId]. */
    fun requireTenantPermission(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    )

    /** Where [actorId] holds the view [permissionCode], without refusing. */
    fun branchVisibility(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ): DepositBranchVisibility

    /**
     * Where [actorId] may perform the mutation [permissionCode]: the code and each view it
     * requires, intersected. Refuses, naming the code, when one is held nowhere.
     */
    fun mutationBranchVisibility(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ): DepositBranchVisibility
}
