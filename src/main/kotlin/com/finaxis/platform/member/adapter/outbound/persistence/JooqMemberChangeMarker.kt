package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.member.application.MemberChangeMarker
import com.finaxis.platform.member.application.MemberRecord
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.time.OffsetDateTime
import java.util.UUID

/** Writes the member row's stamps only. */
@Component
class JooqMemberChangeMarker(
    private val dsl: DSLContext,
) : MemberChangeMarker {
    override fun markChanged(
        member: MemberRecord,
        actorId: UUID,
    ) {
        dsl
            .update(MEMBER)
            .set(MEMBER.UPDATED_AT, OffsetDateTime.now())
            .set(MEMBER.UPDATED_BY, actorId)
            .where(MEMBER.ORGANISATION_ID.eq(member.organisationId))
            .and(MEMBER.ID.eq(member.id))
            .execute()
    }
}
