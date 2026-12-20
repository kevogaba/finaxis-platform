package com.finaxis.platform.iam.adapter.outbound.authorization

import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.iam.application.authorization.AuthorizationService
import com.finaxis.platform.regulatory.RegulatoryPermissionGuard
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Identity implementation of the regulatory permission port (#509, decision B), so regulatory can
 * enforce permission codes without depending on the identity module. Mirrors
 * [AccountingPermissionGuardAdapter]: the check goes through `requirePermissionWithViews`, so a
 * mutation code is checked together with every view the catalogue pairs with it (ADR 0030,
 * decision 4), at platform scope.
 */
@Component
class RegulatoryPermissionGuardAdapter(
    private val authorizationService: AuthorizationService,
) : RegulatoryPermissionGuard {
    override fun requirePlatformPermission(
        actorId: UUID,
        permissionCode: String,
    ) {
        authorizationService.requirePermissionWithViews(
            actorId,
            PlatformOrganisation.ID,
            permissionCode,
        )
    }

    override fun requireTenantPermission(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ) {
        authorizationService.requirePermissionWithViews(actorId, organisationId, permissionCode)
    }
}
