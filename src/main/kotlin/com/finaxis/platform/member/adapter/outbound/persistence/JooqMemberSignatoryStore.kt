package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_SIGNATORY
import com.finaxis.platform.member.MandateRule
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.MemberSignatory
import com.finaxis.platform.member.application.MemberSignatoryInput
import com.finaxis.platform.member.application.MemberSignatoryStore
import com.finaxis.platform.member.application.SignatoryName
import com.finaxis.platform.member.application.SignedForMember
import com.finaxis.platform.member.application.SignedForPage
import com.finaxis.platform.member.application.SignedForSearch
import com.finaxis.platform.member.domain.MemberStatus
import com.finaxis.platform.member.domain.countsTowardsMandate
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.OffsetDateTime
import java.util.UUID

/** Signatories in PostgreSQL. Every statement is restricted to one tenant. */
@Component
class JooqMemberSignatoryStore(
    private val dsl: DSLContext,
) : MemberSignatoryStore {
    override fun current(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberSignatory> = read(organisationId, memberId)

    override fun names(
        organisationId: UUID,
        memberIds: Set<UUID>,
        visibleBranchIds: Set<UUID>?,
    ): Map<UUID, SignatoryName> {
        if (memberIds.isEmpty()) return emptyMap()
        var condition: Condition =
            MEMBER.ORGANISATION_ID.eq(organisationId).and(MEMBER.ID.`in`(memberIds))
        visibleBranchIds?.let { condition = condition.and(MEMBER.HOME_BRANCH_ID.`in`(it)) }
        return dsl
            .select(MEMBER.ID, MEMBER.MEMBER_NUMBER, MEMBER.DISPLAY_NAME)
            .from(MEMBER)
            .where(condition)
            .fetch()
            .associate {
                checkNotNull(it[MEMBER.ID]) to
                    SignatoryName(it[MEMBER.MEMBER_NUMBER], checkNotNull(it[MEMBER.DISPLAY_NAME]))
            }
    }

    override fun signedForBy(
        organisationId: UUID,
        signatoryMemberIds: Set<UUID>,
    ): Set<UUID> {
        if (signatoryMemberIds.isEmpty()) return emptySet()
        return dsl
            .selectDistinct(MEMBER_SIGNATORY.MEMBER_ID)
            .from(MEMBER_SIGNATORY)
            .join(MEMBER)
            .on(MEMBER.ORGANISATION_ID.eq(MEMBER_SIGNATORY.ORGANISATION_ID))
            .and(MEMBER.ID.eq(MEMBER_SIGNATORY.SIGNATORY_MEMBER_ID))
            .where(MEMBER_SIGNATORY.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_SIGNATORY.SIGNATORY_MEMBER_ID.`in`(signatoryMemberIds))
            .and(MEMBER_SIGNATORY.ENDED_AT.isNull)
            .and(
                MEMBER.STATUS.`in`(
                    MemberStatus.entries.filter { it.countsTowardsMandate }.map { it.name },
                ),
            ).fetch { checkNotNull(it.value1()) }
            .toSet()
    }

    override fun signedFor(search: SignedForSearch): SignedForPage {
        var condition: Condition =
            MEMBER_SIGNATORY.ORGANISATION_ID
                .eq(search.organisationId)
                .and(MEMBER_SIGNATORY.SIGNATORY_MEMBER_ID.eq(search.signatoryMemberId))
                .and(MEMBER_SIGNATORY.ENDED_AT.isNull)
        search.visibleBranchIds?.let { condition = condition.and(MEMBER.HOME_BRANCH_ID.`in`(it)) }
        val from =
            MEMBER_SIGNATORY
                .join(MEMBER)
                .on(MEMBER.ORGANISATION_ID.eq(MEMBER_SIGNATORY.ORGANISATION_ID))
                .and(MEMBER.ID.eq(MEMBER_SIGNATORY.MEMBER_ID))
        val items =
            dsl
                .select(
                    MEMBER.ID,
                    MEMBER.MEMBER_TYPE,
                    MEMBER.STATUS,
                    MEMBER.MEMBER_NUMBER,
                    MEMBER.DISPLAY_NAME,
                    MEMBER.MANDATE_RULE,
                    MEMBER_SIGNATORY.ROLE,
                ).from(from)
                .where(condition)
                .orderBy(DSL.lower(MEMBER.DISPLAY_NAME), MEMBER.ID)
                .limit(search.size)
                .offset(search.page.toLong() * search.size)
                .fetch { row ->
                    SignedForMember(
                        memberId = checkNotNull(row[MEMBER.ID]),
                        memberType = MemberType.valueOf(checkNotNull(row[MEMBER.MEMBER_TYPE])),
                        status = MemberStatus.valueOf(checkNotNull(row[MEMBER.STATUS])),
                        memberNumber = row[MEMBER.MEMBER_NUMBER],
                        displayName = checkNotNull(row[MEMBER.DISPLAY_NAME]),
                        mandateRule = row[MEMBER.MANDATE_RULE]?.let(MandateRule::valueOf),
                        role = checkNotNull(row[MEMBER_SIGNATORY.ROLE]),
                    )
                }
        val total = dsl.fetchCount(dsl.selectOne().from(from).where(condition))
        return SignedForPage(items, total.toLong())
    }

    override fun lockCurrent(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberSignatory> {
        // In id order, so that two checks sharing signatories take them alike.
        dsl
            .select(MEMBER.ID)
            .from(MEMBER)
            .where(MEMBER.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER.ID.`in`(read(organisationId, memberId).map { it.signatoryMemberId }))
            .orderBy(MEMBER.ID)
            .forShare()
            .fetch()
        return read(organisationId, memberId)
    }

    override fun lockEligible(
        organisationId: UUID,
        memberIds: Collection<UUID>,
    ): Set<UUID> =
        dsl
            .select(MEMBER.ID)
            .from(MEMBER)
            .where(MEMBER.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER.ID.`in`(memberIds))
            .and(MEMBER.MEMBER_TYPE.eq(MemberType.INDIVIDUAL.name))
            .and(MEMBER.ERASED_AT.isNull)
            .orderBy(MEMBER.ID)
            .forShare()
            .fetch(MEMBER.ID)
            .filterNotNull()
            .toSet()

    override fun insert(
        organisationId: UUID,
        memberId: UUID,
        signatory: MemberSignatoryInput,
        actorId: UUID,
    ): UUID {
        val now = OffsetDateTime.now()
        return checkNotNull(
            dsl
                .insertInto(MEMBER_SIGNATORY)
                .set(MEMBER_SIGNATORY.ORGANISATION_ID, organisationId)
                .set(MEMBER_SIGNATORY.MEMBER_ID, memberId)
                .set(MEMBER_SIGNATORY.SIGNATORY_MEMBER_ID, signatory.signatoryMemberId)
                .set(MEMBER_SIGNATORY.ROLE, signatory.role)
                .set(MEMBER_SIGNATORY.CREATED_AT, now)
                .set(MEMBER_SIGNATORY.CREATED_BY, actorId)
                .set(MEMBER_SIGNATORY.UPDATED_AT, now)
                .set(MEMBER_SIGNATORY.UPDATED_BY, actorId)
                .returning(MEMBER_SIGNATORY.ID)
                .fetchOne()
                ?.id,
        )
    }

    override fun end(
        organisationId: UUID,
        ids: List<UUID>,
        actorId: UUID,
    ) {
        if (ids.isEmpty()) return
        val now = OffsetDateTime.now()
        dsl
            .update(MEMBER_SIGNATORY)
            .set(MEMBER_SIGNATORY.ENDED_AT, now)
            .set(MEMBER_SIGNATORY.UPDATED_AT, now)
            .set(MEMBER_SIGNATORY.UPDATED_BY, actorId)
            .set(MEMBER_SIGNATORY.ROW_VERSION, MEMBER_SIGNATORY.ROW_VERSION.plus(1))
            .where(MEMBER_SIGNATORY.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_SIGNATORY.ID.`in`(ids))
            .execute()
    }

    private fun read(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberSignatory> =
        dsl
            .select(
                MEMBER_SIGNATORY.ID,
                MEMBER_SIGNATORY.SIGNATORY_MEMBER_ID,
                MEMBER_SIGNATORY.ROLE,
                MEMBER.STATUS,
                MEMBER.MEMBER_NUMBER,
                MEMBER.DISPLAY_NAME,
                MEMBER.HOME_BRANCH_ID,
            ).from(MEMBER_SIGNATORY)
            .join(MEMBER)
            .on(MEMBER.ORGANISATION_ID.eq(MEMBER_SIGNATORY.ORGANISATION_ID))
            .and(MEMBER.ID.eq(MEMBER_SIGNATORY.SIGNATORY_MEMBER_ID))
            .where(MEMBER_SIGNATORY.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_SIGNATORY.MEMBER_ID.eq(memberId))
            .and(MEMBER_SIGNATORY.ENDED_AT.isNull)
            .orderBy(MEMBER_SIGNATORY.SIGNATORY_MEMBER_ID)
            .fetch { row ->
                MemberSignatory(
                    id = checkNotNull(row[MEMBER_SIGNATORY.ID]),
                    signatoryMemberId = checkNotNull(row[MEMBER_SIGNATORY.SIGNATORY_MEMBER_ID]),
                    role = checkNotNull(row[MEMBER_SIGNATORY.ROLE]),
                    status = MemberStatus.valueOf(checkNotNull(row[MEMBER.STATUS])),
                    memberNumber = row[MEMBER.MEMBER_NUMBER],
                    displayName = checkNotNull(row[MEMBER.DISPLAY_NAME]),
                    homeBranchId = checkNotNull(row[MEMBER.HOME_BRANCH_ID]),
                )
            }
}
