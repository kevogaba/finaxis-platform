package com.finaxis.platform.regulatory.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.regulatory.RegulatoryPermissionGuard
import com.finaxis.platform.regulatory.domain.RegulatoryPermissions
import java.util.UUID

// A fixture for PermissionFreeReadRuleTests, in the anchored regulatory query package so the
// actorId clause of ReadGateRules.gatedQueryMethodsTakeTheCaller selects it. It is not a bean and
// nothing in production code reaches it.

/**
 * A regulatory query service whose marked method names its actor second, not first. The rule must
 * refuse it: the first parameter is the one the guard's caller is read from.
 */
class ActorlessRegulatoryFixtureQueryService(
    private val permissions: RegulatoryPermissionGuard,
) {
    /** Checks the caller's permission, but takes the pack id before the actor. */
    @GatedRead
    fun pack(
        packId: UUID,
        actorId: UUID,
    ): String {
        permissions.requirePlatformPermission(actorId, RegulatoryPermissions.PACK_VIEW)
        return packId.toString()
    }
}
