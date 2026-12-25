package com.finaxis.platform.shares.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.shares.SharePermissionGuard
import com.finaxis.platform.shares.domain.SharePermissions
import java.util.UUID

// A fixture for ShareActorRuleTests, in the anchored share query package. It is not a bean and
// nothing in production code reaches it.

/**
 * A share query whose marked method takes bare ids instead of a [ShareActor]. A bare id can come
 * from a path or a body, so the rule must refuse it.
 */
class UuidActorShareFixtureQueryService(
    private val guard: SharePermissionGuard,
) {
    /** Checks the named actor's permission, then answers with the tenant it was given. */
    @GatedRead
    fun read(
        actorId: UUID,
        organisationId: UUID,
    ): String {
        guard.requireTenantPermission(actorId, organisationId, SharePermissions.PRODUCT_VIEW)
        return organisationId.toString()
    }
}
