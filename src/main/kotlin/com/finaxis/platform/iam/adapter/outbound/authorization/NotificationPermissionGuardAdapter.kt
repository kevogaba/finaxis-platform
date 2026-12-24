package com.finaxis.platform.iam.adapter.outbound.authorization

import com.finaxis.platform.iam.application.authorization.AuthorizationService
import com.finaxis.platform.notifications.NotificationPermissionGuard
import org.springframework.stereotype.Component
import java.util.UUID

/** Implements the notifications module's permission port with the central authorization service. */
@Component
class NotificationPermissionGuardAdapter(
    private val authorizationService: AuthorizationService,
) : NotificationPermissionGuard {
    override fun requireTenantPermission(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ) {
        authorizationService.requirePermissionWithViews(actorId, organisationId, permissionCode)
    }
}
