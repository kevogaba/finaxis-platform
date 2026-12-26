package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.member.AdmittedMember
import com.finaxis.platform.member.AdmittedMembers
import com.finaxis.platform.member.domain.MemberStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.impl.DSL
import org.springframework.stereotype.Repository
import java.util.UUID

/** [AdmittedMembers] over the register; it reads no personal data. */
@Repository
class JooqAdmittedMembers(
    private val dsl: DSLContext,
) : AdmittedMembers {
    override fun find(
        organisationId: UUID,
        memberIds: Set<UUID>,
    ): List<AdmittedMember> =
        read(organisationId, MEMBER.ID.`in`(memberIds), limit = memberIds.size)

    override fun lock(
        organisationId: UUID,
        memberIds: Set<UUID>,
    ): List<AdmittedMember> =
        query(organisationId, MEMBER.ID.`in`(memberIds), limit = memberIds.size)
            .forShare()
            .fetch(::admitted)

    override fun findByNumber(
        organisationId: UUID,
        memberNumbers: Set<String>,
    ): Map<String, AdmittedMember> =
        read(organisationId, MEMBER.MEMBER_NUMBER.`in`(memberNumbers), limit = memberNumbers.size)
            .associateBy { it.memberNumber }

    override fun page(
        organisationId: UUID,
        branchIds: Set<UUID>?,
        after: UUID?,
        limit: Int,
    ): List<AdmittedMember> {
        val inBranches = branchIds?.let { MEMBER.HOME_BRANCH_ID.`in`(it) } ?: DSL.noCondition()
        val later = after?.let { MEMBER.ID.gt(it) } ?: DSL.noCondition()
        return read(organisationId, inBranches.and(later), limit)
    }

    private fun read(
        organisationId: UUID,
        condition: Condition,
        limit: Int,
    ): List<AdmittedMember> = query(organisationId, condition, limit).fetch(::admitted)

    private fun query(
        organisationId: UUID,
        condition: Condition,
        limit: Int,
    ) = dsl
        .select(MEMBER.ID, MEMBER.MEMBER_NUMBER, MEMBER.HOME_BRANCH_ID, MEMBER.ADMITTED_ON)
        .from(MEMBER)
        .where(MEMBER.ORGANISATION_ID.eq(organisationId))
        .and(MEMBER.STATUS.`in`(STAYING))
        .and(condition)
        .orderBy(MEMBER.ID)
        .limit(limit)

    private fun admitted(row: Record): AdmittedMember =
        AdmittedMember(
            checkNotNull(row[MEMBER.ID]),
            checkNotNull(row[MEMBER.MEMBER_NUMBER]),
            checkNotNull(row[MEMBER.HOME_BRANCH_ID]),
            checkNotNull(row[MEMBER.ADMITTED_ON]),
        )

    private companion object {
        val STAYING =
            listOf(MemberStatus.ACTIVE, MemberStatus.DORMANT, MemberStatus.SUSPENDED).map {
                it.name
            }
    }
}
