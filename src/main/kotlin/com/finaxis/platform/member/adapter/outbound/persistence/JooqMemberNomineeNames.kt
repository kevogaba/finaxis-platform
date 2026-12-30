package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.MEMBER_RELATED_PARTY
import com.finaxis.platform.member.MemberNomineeNames
import org.jooq.DSLContext
import org.springframework.stereotype.Repository
import java.util.UUID

/** [MemberNomineeNames] over the related parties; it decrypts nothing. */
@Repository
class JooqMemberNomineeNames(
    private val dsl: DSLContext,
) : MemberNomineeNames {
    override fun of(
        organisationId: UUID,
        relatedPartyIds: Set<UUID>,
    ): Map<UUID, String> {
        if (relatedPartyIds.isEmpty()) return emptyMap()
        return dsl
            .select(MEMBER_RELATED_PARTY.ID, MEMBER_RELATED_PARTY.FULL_NAME)
            .from(MEMBER_RELATED_PARTY)
            .where(MEMBER_RELATED_PARTY.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_RELATED_PARTY.ID.`in`(relatedPartyIds))
            .fetch()
            .associate { checkNotNull(it.value1()) to checkNotNull(it.value2()) }
    }
}
