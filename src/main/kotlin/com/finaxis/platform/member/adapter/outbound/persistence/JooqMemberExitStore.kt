package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.MemberExitRecord
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_EXIT
import com.finaxis.platform.member.MemberExitKind
import com.finaxis.platform.member.application.exit.MemberExit
import com.finaxis.platform.member.application.exit.MemberExitPage
import com.finaxis.platform.member.application.exit.MemberExitSearch
import com.finaxis.platform.member.application.exit.MemberExitStore
import com.finaxis.platform.member.application.exit.NewMemberExit
import com.finaxis.platform.member.application.exit.PendingExitWithdrawal
import com.finaxis.platform.member.application.exit.QueuedMemberExit
import com.finaxis.platform.member.application.exit.QueuedMemberExitPage
import com.finaxis.platform.member.domain.MemberExitStatus
import com.finaxis.platform.member.domain.MemberStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.JSONB
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Exits in PostgreSQL. Every statement is restricted to one tenant. */
@Component
class JooqMemberExitStore(
    private val dsl: DSLContext,
) : MemberExitStore {
    override fun insert(exit: NewMemberExit): MemberExit? {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(MEMBER_EXIT)
            .set(MEMBER_EXIT.ORGANISATION_ID, exit.organisationId)
            .set(MEMBER_EXIT.MEMBER_ID, exit.memberId)
            .set(MEMBER_EXIT.EXIT_KIND, exit.kind.name)
            .set(MEMBER_EXIT.NOTICE_GIVEN_ON, exit.noticeGivenOn)
            .set(MEMBER_EXIT.EFFECTIVE_ON, exit.effectiveOn)
            .set(MEMBER_EXIT.PREVIOUS_STATUS, exit.previousStatus.name)
            .set(MEMBER_EXIT.RESOLUTION_REFERENCE, exit.resolutionReference)
            .set(MEMBER_EXIT.STATUS, MemberExitStatus.REQUESTED.name)
            .set(MEMBER_EXIT.REQUESTED_BY, exit.actorId)
            .set(MEMBER_EXIT.CREATED_AT, now)
            .set(MEMBER_EXIT.CREATED_BY, exit.actorId)
            .set(MEMBER_EXIT.UPDATED_AT, now)
            .set(MEMBER_EXIT.UPDATED_BY, exit.actorId)
            .onConflictDoNothing()
            .returning()
            .fetchOne()
            ?.toExit()
    }

    override fun openId(
        organisationId: UUID,
        memberId: UUID,
    ): UUID? =
        dsl
            .select(MEMBER_EXIT.ID)
            .from(MEMBER_EXIT)
            .where(ofMemberCondition(organisationId, memberId))
            .and(MEMBER_EXIT.STATUS.eq(MemberExitStatus.REQUESTED.name))
            .fetchOne(MEMBER_EXIT.ID)

    override fun find(
        organisationId: UUID,
        memberId: UUID,
        exitId: UUID,
    ): MemberExit? =
        dsl
            .selectFrom(MEMBER_EXIT)
            .where(ofMemberCondition(organisationId, memberId))
            .and(MEMBER_EXIT.ID.eq(exitId))
            .fetchOne { it.toExit() }

    override fun lock(
        organisationId: UUID,
        memberId: UUID,
        exitId: UUID,
    ): MemberExit? =
        dsl
            .selectFrom(MEMBER_EXIT)
            .where(ofMemberCondition(organisationId, memberId))
            .and(MEMBER_EXIT.ID.eq(exitId))
            .forUpdate()
            .fetchOne { it.toExit() }

    override fun write(
        before: MemberExit,
        after: MemberExit,
        actorId: UUID,
    ): MemberExit =
        checkNotNull(
            dsl
                .update(MEMBER_EXIT)
                .set(MEMBER_EXIT.STATUS, after.status.name)
                .set(MEMBER_EXIT.DEATH_RECORD_DOCUMENT_ID, after.deathRecordDocumentId)
                .set(MEMBER_EXIT.SIGNED_FORM_DOCUMENT_ID, after.signedFormDocumentId)
                .set(MEMBER_EXIT.RESOLUTION_REFERENCE, after.resolutionReference)
                .set(MEMBER_EXIT.RESOLUTION_RECORDED_BY, after.resolutionRecordedBy)
                .set(
                    MEMBER_EXIT.CLEARANCE,
                    JSONB.jsonb(
                        MemberExitClearanceCodec.encode(after.clearance),
                    ),
                ).set(MEMBER_EXIT.WITHDRAWAL_REQUESTED_BY, after.withdrawal?.requestedBy)
                .set(
                    MEMBER_EXIT.WITHDRAWAL_REQUESTED_AT,
                    after.withdrawal?.requestedAt?.atOffset(ZoneOffset.UTC),
                ).set(MEMBER_EXIT.WITHDRAWAL_REASON, after.withdrawal?.reason)
                .set(MEMBER_EXIT.DECIDED_BY, after.decidedBy)
                .set(MEMBER_EXIT.DECIDED_AT, after.decidedAt?.atOffset(ZoneOffset.UTC))
                .set(MEMBER_EXIT.UPDATED_AT, OffsetDateTime.now())
                .set(MEMBER_EXIT.UPDATED_BY, actorId)
                .set(MEMBER_EXIT.ROW_VERSION, MEMBER_EXIT.ROW_VERSION.plus(1))
                .where(MEMBER_EXIT.ORGANISATION_ID.eq(before.organisationId))
                .and(MEMBER_EXIT.ID.eq(before.id))
                .and(MEMBER_EXIT.ROW_VERSION.eq(before.rowVersion))
                .returning()
                .fetchOne(),
        ) { "The locked exit ${before.id} was not written." }
            .toExit()

    override fun ofMember(
        organisationId: UUID,
        memberId: UUID,
        page: Int,
        size: Int,
    ): MemberExitPage {
        val condition = ofMemberCondition(organisationId, memberId)
        val items =
            dsl
                .selectFrom(MEMBER_EXIT)
                .where(condition)
                .orderBy(MEMBER_EXIT.ID.desc())
                .limit(size)
                .offset(page.toLong() * size)
                .fetch { it.toExit() }
        return MemberExitPage(items, dsl.fetchCount(MEMBER_EXIT, condition).toLong())
    }

    override fun search(search: MemberExitSearch): QueuedMemberExitPage {
        var condition: Condition =
            MEMBER_EXIT.ORGANISATION_ID
                .eq(search.organisationId)
                // Inlined, so the partial index over the open ones serves a generic plan too.
                .and(MEMBER_EXIT.STATUS.eq(DSL.inline(search.status.name)))
                .and(MEMBER.ERASED_AT.isNull)
        search.kind?.let { condition = condition.and(MEMBER_EXIT.EXIT_KIND.eq(it.name)) }
        search.withdrawalPending?.let { pending ->
            val waiting =
                MEMBER_EXIT.STATUS
                    .eq(MemberExitStatus.REQUESTED.name)
                    .and(MEMBER_EXIT.WITHDRAWAL_REQUESTED_BY.isNotNull)
            condition = condition.and(if (pending) waiting else DSL.not(waiting))
        }
        search.visibleBranchIds?.let { condition = condition.and(MEMBER.HOME_BRANCH_ID.`in`(it)) }
        val joined =
            MEMBER_EXIT
                .join(MEMBER)
                .on(MEMBER.ORGANISATION_ID.eq(MEMBER_EXIT.ORGANISATION_ID))
                .and(MEMBER.ID.eq(MEMBER_EXIT.MEMBER_ID))
        val items =
            dsl
                .select(
                    MEMBER_EXIT.asterisk(),
                    MEMBER.MEMBER_NUMBER,
                    MEMBER.DISPLAY_NAME,
                    MEMBER.STATUS,
                ).from(joined)
                .where(condition)
                .orderBy(MEMBER_EXIT.EFFECTIVE_ON, MEMBER_EXIT.ID)
                .limit(search.size)
                .offset(search.page.toLong() * search.size)
                .fetch { row ->
                    QueuedMemberExit(
                        row.into(MEMBER_EXIT).toExit(),
                        row[MEMBER.MEMBER_NUMBER],
                        checkNotNull(row[MEMBER.DISPLAY_NAME]),
                        MemberStatus.valueOf(checkNotNull(row[MEMBER.STATUS])),
                    )
                }
        val total =
            dsl
                .selectCount()
                .from(joined)
                .where(condition)
                .fetchSingle()
                .value1()
        return QueuedMemberExitPage(items, total.toLong())
    }

    override fun evidenceDocumentIds(
        organisationId: UUID,
        memberId: UUID,
    ): Set<UUID> =
        dsl
            .select(MEMBER_EXIT.DEATH_RECORD_DOCUMENT_ID, MEMBER_EXIT.SIGNED_FORM_DOCUMENT_ID)
            .from(MEMBER_EXIT)
            .where(ofMemberCondition(organisationId, memberId))
            .fetch()
            .flatMap { listOfNotNull(it.value1(), it.value2()) }
            .toSet()

    private fun ofMemberCondition(
        organisationId: UUID,
        memberId: UUID,
    ): Condition =
        MEMBER_EXIT.ORGANISATION_ID
            .eq(organisationId)
            .and(MEMBER_EXIT.MEMBER_ID.eq(memberId))

    private fun MemberExitRecord.toExit(): MemberExit =
        MemberExit(
            id = checkNotNull(id),
            organisationId = checkNotNull(organisationId),
            memberId = checkNotNull(memberId),
            kind = MemberExitKind.valueOf(checkNotNull(exitKind)),
            status = MemberExitStatus.valueOf(checkNotNull(status)),
            noticeGivenOn = checkNotNull(noticeGivenOn),
            effectiveOn = checkNotNull(effectiveOn),
            previousStatus = MemberStatus.valueOf(checkNotNull(previousStatus)),
            requestedBy = checkNotNull(requestedBy),
            requestedAt = checkNotNull(createdAt).toInstant(),
            rowVersion = checkNotNull(rowVersion),
            deathRecordDocumentId = deathRecordDocumentId,
            signedFormDocumentId = signedFormDocumentId,
            resolutionReference = resolutionReference,
            withdrawal =
                withdrawalRequestedBy?.let {
                    PendingExitWithdrawal(
                        it,
                        checkNotNull(withdrawalRequestedAt).toInstant(),
                        withdrawalReason,
                    )
                },
            decidedBy = decidedBy,
            decidedAt = decidedAt?.toInstant(),
            resolutionRecordedBy = resolutionRecordedBy,
            clearance = MemberExitClearanceCodec.decode(checkNotNull(clearance).data()),
        )
}
