package com.finaxis.platform.member.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.domain.MemberPermissions
import java.util.UUID

// A fixture for MemberActorRuleTests, in the anchored member query package. It is not a bean and
// nothing in production code reaches it.

/**
 * A member query whose marked method takes bare ids instead of a [MemberActor]. A bare id can
 * come from a path or a body, so the rule must refuse it.
 */
class UuidActorMemberFixtureQueryService(
    private val guard: MemberPermissionGuard,
) {
    /** Checks the named actor's permission, then answers with the tenant it was given. */
    @GatedRead
    fun read(
        actorId: UUID,
        organisationId: UUID,
    ): String {
        guard.branchVisibility(actorId, organisationId, MemberPermissions.VIEW)
        return organisationId.toString()
    }
}
