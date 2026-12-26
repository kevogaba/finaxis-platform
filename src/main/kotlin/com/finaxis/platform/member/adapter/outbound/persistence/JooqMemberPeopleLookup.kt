package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.common.application.ActorRef
import com.finaxis.platform.common.persistence.ActorRefLookup
import com.finaxis.platform.member.application.query.MemberPeopleLookup
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.util.UUID

/** Reads the names through the shared [ActorRefLookup], keeping the tenant's own people. */
@Component
class JooqMemberPeopleLookup(
    dsl: DSLContext,
) : MemberPeopleLookup {
    private val people = ActorRefLookup(dsl)

    override fun named(
        organisationId: UUID,
        userIds: Collection<UUID>,
    ): Map<UUID, ActorRef> = people.find(organisationId, userIds).filterValues { it.member }
}
