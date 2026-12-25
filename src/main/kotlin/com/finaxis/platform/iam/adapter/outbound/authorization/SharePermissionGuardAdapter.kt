package com.finaxis.platform.iam.adapter.outbound.authorization

import com.finaxis.platform.iam.application.authorization.AuthorizationService
import com.finaxis.platform.lifecycle.BranchVisibility
import com.finaxis.platform.shares.ShareBranchVisibility
import com.finaxis.platform.shares.SharePermissionGuard
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Identity implementation of the shares permission port, so the shares module depends on no
 * identity type. A mutation code is checked with every view code the catalogue pairs with it
 * (ADR 0030).
 */
@Component
class SharePermissionGuardAdapter(
    private val authorizationService: AuthorizationService,
) : SharePermissionGuard {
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
    ): ShareBranchVisibility =
        authorizationService
            .branchVisibility(actorId, organisationId, permissionCode)
            .toShareVisibility()

    override fun mutationBranchVisibility(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ): ShareBranchVisibility =
        authorizationService
            .mutationBranchVisibility(actorId, organisationId, permissionCode)
            .toShareVisibility()

    private fun BranchVisibility.toShareVisibility(): ShareBranchVisibility =
        when (this) {
            is BranchVisibility.AllBranches -> ShareBranchVisibility.TenantWide
            is BranchVisibility.Branches -> ShareBranchVisibility.Branches(branchIds)
        }
}
