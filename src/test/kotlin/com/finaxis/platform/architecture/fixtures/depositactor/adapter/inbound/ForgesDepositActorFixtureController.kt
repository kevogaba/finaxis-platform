package com.finaxis.platform.architecture.fixtures.depositactor.adapter.inbound

import com.finaxis.platform.deposits.application.query.DepositActor
import java.util.UUID

/**
 * Non-compliant: an inbound adapter that builds a deposit actor from ids the request names.
 * `DepositActorRuleTests` must refuse it: only `DepositCaller` builds an actor, from the
 * authenticated request.
 */
class ForgesDepositActorFixtureController {
    /** Builds the actor from raw ids, so any person and any tenant could be named. */
    fun read(
        rawActorId: String,
        rawTenantId: String,
    ): DepositActor = DepositActor(UUID.fromString(rawActorId), UUID.fromString(rawTenantId))
}
