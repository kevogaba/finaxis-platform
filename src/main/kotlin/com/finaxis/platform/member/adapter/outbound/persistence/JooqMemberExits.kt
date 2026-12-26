package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.MEMBER_EXIT
import com.finaxis.platform.jooq.tables.references.MEMBER_RELATED_PARTY
import com.finaxis.platform.member.MemberExitKind
import com.finaxis.platform.member.MemberExits
import com.finaxis.platform.member.MemberNominee
import com.finaxis.platform.member.OpenMemberExit
import com.finaxis.platform.member.domain.MemberExitStatus
import com.finaxis.platform.member.domain.RelationKind
import org.jooq.DSLContext
import org.springframework.stereotype.Repository
import java.util.UUID

/** [MemberExits] over the exits and the related parties; it decrypts nothing. */
@Repository
class JooqMemberExits(
    private val dsl: DSLContext,
) : MemberExits {
    override fun open(
        organisationId: UUID,
        memberId: UUID,
    ): OpenMemberExit? =
        dsl
            .select(MEMBER_EXIT.ID, MEMBER_EXIT.EXIT_KIND, MEMBER_EXIT.CREATED_AT)
            .from(MEMBER_EXIT)
            .where(MEMBER_EXIT.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_EXIT.MEMBER_ID.eq(memberId))
            .and(MEMBER_EXIT.STATUS.eq(MemberExitStatus.REQUESTED.name))
            .fetchOne {
                OpenMemberExit(
                    checkNotNull(it[MEMBER_EXIT.ID]),
                    MemberExitKind.valueOf(checkNotNull(it[MEMBER_EXIT.EXIT_KIND])),
                    checkNotNull(it[MEMBER_EXIT.CREATED_AT]).toInstant(),
                )
            }

    override fun nominees(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberNominee> =
        dsl
            .select(MEMBER_RELATED_PARTY.ID, MEMBER_RELATED_PARTY.ALLOCATION_PERCENT)
            .from(MEMBER_RELATED_PARTY)
            .where(MEMBER_RELATED_PARTY.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_RELATED_PARTY.MEMBER_ID.eq(memberId))
            .and(MEMBER_RELATED_PARTY.RELATION_KIND.eq(RelationKind.NOMINEE.name))
            .and(MEMBER_RELATED_PARTY.ENDED_AT.isNull)
            .orderBy(MEMBER_RELATED_PARTY.ID)
            .fetch {
                MemberNominee(
                    checkNotNull(it[MEMBER_RELATED_PARTY.ID]),
                    checkNotNull(it[MEMBER_RELATED_PARTY.ALLOCATION_PERCENT]),
                )
            }
}
