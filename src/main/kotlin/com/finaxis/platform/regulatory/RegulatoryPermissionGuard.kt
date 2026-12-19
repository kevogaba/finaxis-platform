package com.finaxis.platform.regulatory

import java.util.UUID

/**
 * The permission port the regulatory module checks through (#509, decision B), implemented by
 * `iam`, as `accounting`'s port is. Regulatory packs are platform reference data, so every check
 * is made in the reserved platform organisation.
 */
interface RegulatoryPermissionGuard {
    /**
     * Requires [actorId] to hold [permissionCode] in the platform organisation, together with the
     * view codes the catalogue pairs with it (ADR 0030, decision 4). Throws a
     * `MissingPermissionException` naming the first missing code when one is absent.
     *
     * A system-actor sentinel (`SystemActor.ID`) PASSES this port without a grant: the
     * authorization check returns early for it. The regulatory services therefore refuse a system
     * actor explicitly, after this check (#509, decision C). A pass here never means "a person may
     * act".
     */
    fun requirePlatformPermission(
        actorId: UUID,
        permissionCode: String,
    )

    /**
     * Requires [actorId] to hold [permissionCode] tenant-wide in [organisationId], with the views
     * the catalogue pairs with it (ADR 0030, decision 4). Used by the tenant regulatory profile
     * (#513). A system actor passes, as in [requirePlatformPermission]; no web route acts as one.
     */
    fun requireTenantPermission(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    )
}
