package com.finaxis.platform.notifications

import java.util.UUID

/**
 * Notifications-owned port for permission-code authorization, implemented by the identity module.
 * As on the other module ports, a check of a mutation code also requires the view codes the
 * catalogue pairs with it (ADR 0030 decision 4).
 */
interface NotificationPermissionGuard {
    /** Requires [actorId] to hold [permissionCode] tenant-wide in [organisationId]. */
    fun requireTenantPermission(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    )
}
