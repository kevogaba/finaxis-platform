package com.finaxis.platform.regulatory.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.regulatory.RegulatoryPermissionGuard
import com.finaxis.platform.regulatory.domain.RegulatoryPermissions
import java.util.UUID

// A fixture for RegulatoryActorRuleTests, in the anchored regulatory query package. It is not a
// bean and nothing in production code reaches it.

/**
 * A regulatory query whose marked method takes a bare `UUID` named `actorId` first. The name
 * looks like the caller, but a bare id can come from a path or a body, so the rule must refuse it:
 * the first parameter must be a `RegulatoryActor`, which only `RegulatoryCaller` builds.
 */
class UuidActorRegulatoryFixtureQueryService(
    private val permissions: RegulatoryPermissionGuard,
) {
    /** Checks the named actor's permission, then reads the pack id it was given. */
    @GatedRead
    fun pack(
        actorId: UUID,
        packId: UUID,
    ): String {
        permissions.requirePlatformPermission(actorId, RegulatoryPermissions.PACK_VIEW)
        return packId.toString()
    }
}
