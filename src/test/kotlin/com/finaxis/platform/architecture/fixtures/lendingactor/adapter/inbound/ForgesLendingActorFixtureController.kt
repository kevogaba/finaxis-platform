package com.finaxis.platform.architecture.fixtures.lendingactor.adapter.inbound

import com.finaxis.platform.lending.application.query.LendingActor
import java.util.UUID

/**
 * Non-compliant: an inbound adapter that builds a lending actor from ids the request names.
 * `LendingActorRuleTests` must refuse it: only `LendingCaller` builds an actor, from the
 * authenticated request.
 */
class ForgesLendingActorFixtureController {
    /** Builds the actor from raw ids, so any person and any tenant could be named. */
    fun read(
        rawActorId: String,
        rawTenantId: String,
    ): LendingActor = LendingActor(UUID.fromString(rawActorId), UUID.fromString(rawTenantId))
}
