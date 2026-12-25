package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.MEMBER_TRANSITION_LOG
import com.finaxis.platform.member.application.MemberAdmissionRecord
import com.finaxis.platform.member.application.MemberHistoryStore
import com.finaxis.platform.member.application.MemberTransitionEntry
import com.finaxis.platform.member.application.MemberTransitionPage
import com.finaxis.platform.member.domain.MemberTransition
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

private val DECISIONS =
    listOf(
        MemberTransition.APPROVE,
        MemberTransition.REJECT,
        MemberTransition.RETURN,
        MemberTransition.RETURN_UNVERIFIED,
    ).map { it.name }

private val REASONED =
    listOf(
        MemberTransition.REJECT,
        MemberTransition.RETURN,
        MemberTransition.RETURN_UNVERIFIED,
        MemberTransition.WITHDRAW,
        MemberTransition.WITHDRAW_APPROVED,
    ).map { it.name }

/** The metadata key a submission and an admission record the by-law version under. */
private const val BYLAW_VERSION_KEY = "bylawVersionId"

/** A member's transition log, read. */
@Component
class JooqMemberHistoryStore(
    private val dsl: DSLContext,
) : MemberHistoryStore {
    override fun decidedBy(
        organisationId: UUID,
        memberId: UUID,
    ): UUID? {
        val submittedAt =
            DSL
                .select(DSL.max(MEMBER_TRANSITION_LOG.CREATED_AT))
                .from(MEMBER_TRANSITION_LOG)
                .where(ofMember(organisationId, memberId))
                .and(MEMBER_TRANSITION_LOG.TRANSITION_NAME.eq(MemberTransition.SUBMIT.name))
        return dsl
            .select(MEMBER_TRANSITION_LOG.CREATED_BY)
            .from(MEMBER_TRANSITION_LOG)
            .where(ofMember(organisationId, memberId))
            .and(MEMBER_TRANSITION_LOG.TRANSITION_NAME.`in`(DECISIONS))
            .and(MEMBER_TRANSITION_LOG.CREATED_AT.ge(submittedAt))
            .orderBy(MEMBER_TRANSITION_LOG.CREATED_AT.desc(), MEMBER_TRANSITION_LOG.ID.desc())
            .limit(1)
            .fetchOne()
            ?.value1()
    }

    override fun submittedBylawVersion(
        organisationId: UUID,
        memberId: UUID,
    ): UUID? =
        dsl
            .select(
                DSL.jsonbGetAttributeAsText(
                    MEMBER_TRANSITION_LOG.METADATA_JSONB,
                    BYLAW_VERSION_KEY,
                ),
            ).from(MEMBER_TRANSITION_LOG)
            .where(ofMember(organisationId, memberId))
            .and(MEMBER_TRANSITION_LOG.TRANSITION_NAME.eq(MemberTransition.SUBMIT.name))
            .orderBy(MEMBER_TRANSITION_LOG.CREATED_AT.desc(), MEMBER_TRANSITION_LOG.ID.desc())
            .limit(1)
            .fetchOne()
            ?.value1()
            ?.let(UUID::fromString)

    override fun admission(
        organisationId: UUID,
        memberId: UUID,
    ): MemberAdmissionRecord? {
        fun key(name: String) =
            DSL.jsonbGetAttributeAsText(MEMBER_TRANSITION_LOG.METADATA_JSONB, name).`as`(name)
        return dsl
            .select(
                MEMBER_TRANSITION_LOG.CREATED_BY,
                key(BYLAW_VERSION_KEY),
                key("mappingSetId"),
                key("journalEntryId"),
                key("journalReference"),
            ).from(MEMBER_TRANSITION_LOG)
            .where(ofMember(organisationId, memberId))
            .and(MEMBER_TRANSITION_LOG.TRANSITION_NAME.eq(MemberTransition.ADMIT.name))
            .orderBy(MEMBER_TRANSITION_LOG.CREATED_AT.desc(), MEMBER_TRANSITION_LOG.ID.desc())
            .limit(1)
            .fetchOne()
            ?.let { row ->
                MemberAdmissionRecord(
                    actorId = row.value1(),
                    bylawVersionId = row.value2()?.let(UUID::fromString),
                    mappingSetId = row.value3()?.let(UUID::fromString),
                    journalEntryId = row.value4()?.let(UUID::fromString),
                    journalReference = row.value5(),
                )
            }
    }

    override fun latestReasonedId(
        organisationId: UUID,
        memberId: UUID,
    ): UUID? =
        dsl
            .select(MEMBER_TRANSITION_LOG.ID)
            .from(MEMBER_TRANSITION_LOG)
            .where(ofMember(organisationId, memberId))
            .and(MEMBER_TRANSITION_LOG.TRANSITION_NAME.`in`(REASONED))
            .orderBy(MEMBER_TRANSITION_LOG.CREATED_AT.desc(), MEMBER_TRANSITION_LOG.ID.desc())
            .limit(1)
            .fetchOne()
            ?.value1()

    override fun page(
        organisationId: UUID,
        memberId: UUID,
        page: Int,
        size: Int,
    ): MemberTransitionPage {
        val condition = ofMember(organisationId, memberId)
        val items =
            dsl
                .selectFrom(MEMBER_TRANSITION_LOG)
                .where(condition)
                .orderBy(MEMBER_TRANSITION_LOG.CREATED_AT.desc(), MEMBER_TRANSITION_LOG.ID.desc())
                .limit(size)
                .offset(page.toLong() * size)
                .fetch { row ->
                    MemberTransitionEntry(
                        id = checkNotNull(row.id),
                        transition = checkNotNull(row.transitionName),
                        fromStatus = checkNotNull(row.statusFrom),
                        toStatus = checkNotNull(row.statusTo),
                        occurredAt = checkNotNull(row.createdAt).toInstant(),
                        actorId = row.createdBy,
                    )
                }
        return MemberTransitionPage(
            items,
            dsl.fetchCount(MEMBER_TRANSITION_LOG, condition).toLong(),
        )
    }

    private fun ofMember(
        organisationId: UUID,
        memberId: UUID,
    ): Condition =
        MEMBER_TRANSITION_LOG.ORGANISATION_ID
            .eq(organisationId)
            .and(MEMBER_TRANSITION_LOG.ENTITY_ID.eq(memberId))
}
