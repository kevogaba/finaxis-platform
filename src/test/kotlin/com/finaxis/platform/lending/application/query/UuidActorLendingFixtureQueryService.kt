package com.finaxis.platform.lending.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.lending.LendingPermissionGuard
import com.finaxis.platform.lending.domain.LendingPermissions
import java.util.UUID

// A fixture for LendingActorRuleTests, in the anchored lending query package. It is not a bean and
// nothing in production code reaches it.

/**
 * A lending query whose marked method takes bare ids instead of a [LendingActor]. A bare id can
 * come from a path or a body, so the rule must refuse it.
 */
class UuidActorLendingFixtureQueryService(
    private val guard: LendingPermissionGuard,
) {
    /** Checks the named actor's permission, then answers with the tenant it was given. */
    @GatedRead
    fun read(
        actorId: UUID,
        organisationId: UUID,
    ): String {
        guard.requireTenantPermission(actorId, organisationId, LendingPermissions.POLICY_VIEW)
        return organisationId.toString()
    }
}
