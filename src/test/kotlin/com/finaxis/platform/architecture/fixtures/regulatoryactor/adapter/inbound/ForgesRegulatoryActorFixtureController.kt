package com.finaxis.platform.architecture.fixtures.regulatoryactor.adapter.inbound

import com.finaxis.platform.regulatory.application.query.RegulatoryActor
import java.util.UUID

/**
 * Non-compliant: an inbound adapter that builds a regulatory actor from an id the request names.
 * `RegulatoryActorRuleTests` must refuse it: only `RegulatoryCaller` builds an actor, from the
 * authenticated request.
 */
class ForgesRegulatoryActorFixtureController {
    /** Builds the actor from the raw id in the path, so any person's permissions can be checked. */
    fun read(rawActorId: String): RegulatoryActor = RegulatoryActor(UUID.fromString(rawActorId))
}
