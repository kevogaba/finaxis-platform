package com.finaxis.platform.deposits.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.domain.DepositPermissions
import java.util.UUID

// A fixture for DepositActorRuleTests, in the anchored deposit query package. It is not a bean and
// nothing in production code reaches it.

/**
 * A deposit query whose marked method takes bare ids instead of a [DepositActor]. A bare id can
 * come from a path or a body, so the rule must refuse it.
 */
class UuidActorDepositFixtureQueryService(
    private val guard: DepositPermissionGuard,
) {
    /** Checks the named actor's permission, then answers with the tenant it was given. */
    @GatedRead
    fun read(
        actorId: UUID,
        organisationId: UUID,
    ): String {
        guard.requireTenantPermission(actorId, organisationId, DepositPermissions.BOSA_PRODUCT_VIEW)
        return organisationId.toString()
    }
}
