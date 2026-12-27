package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.member.MemberNumberLookup
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.util.UUID

/** [MemberNumberLookup] over `member`, whose numbers are unique in a tenant. */
@Component
class JooqMemberNumberLookup(
    private val dsl: DSLContext,
) : MemberNumberLookup {
    override fun withNumber(
        organisationId: UUID,
        memberNumber: String,
    ): UUID? =
        dsl
            .select(MEMBER.ID)
            .from(MEMBER)
            .where(MEMBER.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER.MEMBER_NUMBER.eq(memberNumber))
            .fetchOne { it.value1() }
}
