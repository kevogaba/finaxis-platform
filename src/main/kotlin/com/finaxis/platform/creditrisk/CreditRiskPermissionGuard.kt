package com.finaxis.platform.creditrisk

import java.util.UUID

/**
 * Credit-risk-owned port for permission-code authorization, implemented by the identity module. A
 * check of a mutation code also requires the view codes the catalogue pairs with it (ADR 0030
 * decision 4), and a refusal is a
 * [com.finaxis.platform.common.application.MissingPermissionException].
 */
interface CreditRiskPermissionGuard {
    /** The branches where [actorId] holds the view [permissionCode]; refuses a holder of none. */
    fun branchVisibility(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ): CreditRiskBranchVisibility

    /**
     * The branches where [actorId] holds the mutation [permissionCode] and its views; refuses a
     * holder of none, naming the code.
     */
    fun mutationBranchVisibility(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ): CreditRiskBranchVisibility
}
