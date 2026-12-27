package com.finaxis.platform.iam.adapter.outbound.authorization

import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.iam.application.authorization.AuthorizationService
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
}
