package com.finaxis.platform.iam.adapter.outbound.authorization

import com.finaxis.platform.iam.application.authorization.AuthorizationService
import com.finaxis.platform.lifecycle.BranchVisibility
import com.finaxis.platform.payments.PaymentBranchVisibility
import com.finaxis.platform.payments.PaymentPermissionGuard
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Identity implementation of the payments permission port, so the payments module depends on no
 * identity type. A mutation code is checked with every view code the catalogue pairs with it
 * (ADR 0030).
 */
@Component
class PaymentPermissionGuardAdapter(
    private val authorizationService: AuthorizationService,
) : PaymentPermissionGuard {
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
    ): PaymentBranchVisibility =
        authorizationService
            .branchVisibility(actorId, organisationId, permissionCode)
            .toPaymentVisibility()

    override fun mutationBranchVisibility(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ): PaymentBranchVisibility =
        authorizationService
            .mutationBranchVisibility(actorId, organisationId, permissionCode)
            .toPaymentVisibility()

    private fun BranchVisibility.toPaymentVisibility(): PaymentBranchVisibility =
        when (this) {
            is BranchVisibility.AllBranches -> PaymentBranchVisibility.TenantWide
            is BranchVisibility.Branches -> PaymentBranchVisibility.Branches(branchIds)
        }
}
