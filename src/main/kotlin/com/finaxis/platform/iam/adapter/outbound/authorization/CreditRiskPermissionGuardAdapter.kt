package com.finaxis.platform.iam.adapter.outbound.authorization

import com.finaxis.platform.creditrisk.CreditRiskBranchVisibility
import com.finaxis.platform.creditrisk.CreditRiskPermissionGuard
import com.finaxis.platform.iam.application.authorization.AuthorizationService
import com.finaxis.platform.lifecycle.BranchVisibility
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Identity implementation of the credit risk permission port, so that module depends on no
 * identity type. A mutation code is checked with every view code the catalogue pairs with it
 * (ADR 0030).
 */
@Component
class CreditRiskPermissionGuardAdapter(
    private val authorizationService: AuthorizationService,
) : CreditRiskPermissionGuard {
    override fun branchVisibility(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ): CreditRiskBranchVisibility =
        authorizationService
            .branchVisibility(actorId, organisationId, permissionCode)
            .toCreditRiskVisibility()

    override fun mutationBranchVisibility(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ): CreditRiskBranchVisibility =
        authorizationService
            .mutationBranchVisibility(actorId, organisationId, permissionCode)
            .toCreditRiskVisibility()

    private fun BranchVisibility.toCreditRiskVisibility(): CreditRiskBranchVisibility =
        when (this) {
            is BranchVisibility.AllBranches -> CreditRiskBranchVisibility.TenantWide
            is BranchVisibility.Branches -> CreditRiskBranchVisibility.Branches(branchIds)
        }
}
