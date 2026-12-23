package com.finaxis.platform.architecture.fixtures.shareactor.adapter.inbound

import com.finaxis.platform.shares.application.query.ShareActor
import java.util.UUID

/**
 * Non-compliant: an inbound adapter that builds a share actor from ids the request names.
 * `ShareActorRuleTests` must refuse it: only `ShareCaller` builds an actor, from the
 * authenticated request.
 */
class ForgesShareActorFixtureController {
    /** Builds the actor from raw ids, so any person and any tenant could be named. */
    fun read(
        rawActorId: String,
        rawTenantId: String,
    ): ShareActor = ShareActor(UUID.fromString(rawActorId), UUID.fromString(rawTenantId))
}
