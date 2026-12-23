package com.finaxis.platform.architecture.fixtures.memberactor.adapter.inbound

import com.finaxis.platform.member.application.query.MemberActor
import java.util.UUID

/**
 * Non-compliant: an inbound adapter that builds a member actor from ids the request names.
 * `MemberActorRuleTests` must refuse it: only `MemberCaller` builds an actor, from the
 * authenticated request.
 */
class ForgesMemberActorFixtureController {
    /** Builds the actor from raw ids, so any person and any tenant could be named. */
    fun read(
        rawActorId: String,
        rawTenantId: String,
    ): MemberActor = MemberActor(UUID.fromString(rawActorId), UUID.fromString(rawTenantId))
}
