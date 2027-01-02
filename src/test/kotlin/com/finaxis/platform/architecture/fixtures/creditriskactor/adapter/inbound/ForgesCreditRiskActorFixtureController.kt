package com.finaxis.platform.architecture.fixtures.creditriskactor.adapter.inbound

import com.finaxis.platform.creditrisk.application.query.CreditRiskActor
import java.util.UUID

/**
 * Non-compliant: an inbound adapter that builds a credit risk actor from ids the request names.
 * `CreditRiskActorRuleTests` must refuse it: only `CreditRiskCaller` builds an actor, from the
 * authenticated request.
 */
class ForgesCreditRiskActorFixtureController {
    /** Builds the actor from raw ids, so any person and any tenant could be named. */
    fun read(
        rawActorId: String,
        rawTenantId: String,
    ): CreditRiskActor = CreditRiskActor(UUID.fromString(rawActorId), UUID.fromString(rawTenantId))
}
