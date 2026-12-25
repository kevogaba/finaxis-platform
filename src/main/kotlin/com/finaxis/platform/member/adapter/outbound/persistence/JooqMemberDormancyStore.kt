package com.finaxis.platform.member.adapter.outbound.persistence

import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_TRANSITION_LOG
import com.finaxis.platform.member.application.dormancy.DormancyCandidate
import com.finaxis.platform.member.application.dormancy.MemberDormancyStore
import com.finaxis.platform.member.domain.MemberStatus
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/** [MemberDormancyStore] over the register and its history. */
@Component
class JooqMemberDormancyStore(
    private val dsl: DSLContext,
    private val objectMapper: ObjectMapper,
) : MemberDormancyStore {
    override fun activeMembers(
        organisationId: UUID,
        after: UUID?,
        limit: Int,
    ): List<DormancyCandidate> =
        dsl
            .select(MEMBER.ID, MEMBER.ADMITTED_ON)
            .from(MEMBER)
            .where(MEMBER.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER.STATUS.eq(MemberStatus.ACTIVE.name))
            .and(MEMBER.ERASED_AT.isNull)
            .and(after?.let(MEMBER.ID::gt) ?: DSL.noCondition())
            .orderBy(MEMBER.ID)
            .limit(limit)
            .fetch { DormancyCandidate(checkNotNull(it.value1()), checkNotNull(it.value2())) }

    // A member enters `ACTIVE` a handful of times in a life, so their rows are few.
    override fun lastBecameActive(
        organisationId: UUID,
        memberIds: Set<UUID>,
    ): Map<UUID, LocalDate> =
        dsl
            .select(
                MEMBER_TRANSITION_LOG.ENTITY_ID,
                MEMBER_TRANSITION_LOG.METADATA_JSONB,
                MEMBER_TRANSITION_LOG.CREATED_AT,
            ).from(MEMBER_TRANSITION_LOG)
            .where(MEMBER_TRANSITION_LOG.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_TRANSITION_LOG.ENTITY_ID.`in`(memberIds))
            .and(MEMBER_TRANSITION_LOG.STATUS_TO.eq(MemberStatus.ACTIVE.name))
            .fetch {
                val stated =
                    it.value2()?.let { json ->
                        objectMapper.readTree(json.data()).get(BUSINESS_DATE)?.asText()
                    }
                // A row written before the date was stated: the day it was written, in UTC.
                checkNotNull(it.value1()) to
                    (
                        stated?.let(LocalDate::parse)
                            ?: checkNotNull(it.value3())
                                .withOffsetSameInstant(ZoneOffset.UTC)
                                .toLocalDate()
                    )
            }.groupBy({ it.first }, { it.second })
            .mapValues { (_, dates) -> dates.max() }

    private companion object {
        const val BUSINESS_DATE = "businessDate"
    }
}
