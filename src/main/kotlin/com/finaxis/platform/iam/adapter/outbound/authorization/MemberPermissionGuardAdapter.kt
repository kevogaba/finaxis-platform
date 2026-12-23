package com.finaxis.platform.iam.adapter.outbound.authorization

import com.finaxis.platform.iam.application.authorization.AuthorizationService
import com.finaxis.platform.lifecycle.BranchVisibility
import com.finaxis.platform.member.MemberBranchVisibility
import com.finaxis.platform.member.MemberPermissionGuard
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Identity implementation of the member permission port, so the member module depends on no
 * identity type. Mirrors [LifecyclePermissionGuardAdapter], including the central rule that a
 * mutation code is checked with every view code the catalogue pairs with it (ADR 0030).
 */
@Component
class MemberPermissionGuardAdapter(
    private val authorizationService: AuthorizationService,
) : MemberPermissionGuard {
    override fun requireTenantPermission(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ) {
        authorizationService.requirePermissionWithViews(actorId, organisationId, permissionCode)
    }

    override fun requireBranchPermission(
        actorId: UUID,
        organisationId: UUID,
        branchId: UUID,
        permissionCode: String,
    ) {
        authorizationService.requirePermissionWithViews(
            actorId,
            organisationId,
            branchId,
            permissionCode,
        )
    }

    override fun branchVisibility(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ): MemberBranchVisibility =
        authorizationService
            .branchVisibility(actorId, organisationId, permissionCode)
            .toMemberVisibility()

    override fun mutationBranchVisibility(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ): MemberBranchVisibility =
        authorizationService
            .mutationBranchVisibility(actorId, organisationId, permissionCode)
            .toMemberVisibility()

    private fun BranchVisibility.toMemberVisibility(): MemberBranchVisibility =
        when (this) {
            is BranchVisibility.AllBranches -> MemberBranchVisibility.TenantWide
            is BranchVisibility.Branches -> MemberBranchVisibility.Branches(branchIds)
        }
}
