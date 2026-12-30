package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.member.MemberHomeBranches
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.util.UUID

/** [MemberHomeBranches] over `member`; tenant-scoped. */
@Component
class JooqMemberHomeBranches(
    private val dsl: DSLContext,
) : MemberHomeBranches {
    override fun of(
        organisationId: UUID,
        memberIds: Set<UUID>,
    ): Map<UUID, UUID> =
        if (memberIds.isEmpty()) {
            emptyMap()
        } else {
            dsl
                .select(MEMBER.ID, MEMBER.HOME_BRANCH_ID)
                .from(MEMBER)
                .where(MEMBER.ORGANISATION_ID.eq(organisationId))
                .and(MEMBER.ID.`in`(memberIds))
                .fetch()
                .associate { checkNotNull(it.value1()) to checkNotNull(it.value2()) }
        }
}
