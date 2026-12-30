package com.finaxis.platform.iam.adapter.outbound.authorization

import com.finaxis.platform.deposits.DepositBranchVisibility
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.iam.application.authorization.AuthorizationService
import com.finaxis.platform.lifecycle.BranchVisibility
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Identity implementation of the deposits permission port, so the deposits module depends on no
 * identity type. A mutation code is checked with every view code the catalogue pairs with it
 * (ADR 0030).
 */
@Component
class DepositPermissionGuardAdapter(
    private val authorizationService: AuthorizationService,
) : DepositPermissionGuard {
    override fun requireTenantPermission(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ) {
        authorizationService.requirePermissionWithViews(actorId, organisationId, permissionCode)
    }

    override fun branchVisibility(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ): DepositBranchVisibility =
        authorizationService
            .branchVisibility(actorId, organisationId, permissionCode)
            .toDepositVisibility()

    override fun mutationBranchVisibility(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ): DepositBranchVisibility =
        authorizationService
            .mutationBranchVisibility(actorId, organisationId, permissionCode)
            .toDepositVisibility()

    private fun BranchVisibility.toDepositVisibility(): DepositBranchVisibility =
        when (this) {
            is BranchVisibility.AllBranches -> DepositBranchVisibility.TenantWide
            is BranchVisibility.Branches -> DepositBranchVisibility.Branches(branchIds)
        }
}
