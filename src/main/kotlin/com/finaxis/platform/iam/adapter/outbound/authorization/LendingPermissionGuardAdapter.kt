package com.finaxis.platform.iam.adapter.outbound.authorization

import com.finaxis.platform.iam.application.authorization.AuthorizationService
import com.finaxis.platform.lending.LendingBranchVisibility
import com.finaxis.platform.lending.LendingPermissionGuard
import com.finaxis.platform.lifecycle.BranchVisibility
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Identity implementation of the lending permission port, so the lending module depends on no
 * identity type. A mutation code is checked with every view code the catalogue pairs with it
 * (ADR 0030).
 */
@Component
class LendingPermissionGuardAdapter(
    private val authorizationService: AuthorizationService,
) : LendingPermissionGuard {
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
    ): LendingBranchVisibility =
        authorizationService
            .branchVisibility(actorId, organisationId, permissionCode)
            .toLendingVisibility()

    override fun mutationBranchVisibility(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ): LendingBranchVisibility =
        authorizationService
            .mutationBranchVisibility(actorId, organisationId, permissionCode)
            .toLendingVisibility()

    private fun BranchVisibility.toLendingVisibility(): LendingBranchVisibility =
        when (this) {
            is BranchVisibility.AllBranches -> LendingBranchVisibility.TenantWide
            is BranchVisibility.Branches -> LendingBranchVisibility.Branches(branchIds)
        }
}
