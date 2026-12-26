package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.MemberStatusRequestRecord
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_STATUS_REQUEST
import com.finaxis.platform.member.application.status.MemberStatusRequest
import com.finaxis.platform.member.application.status.MemberStatusRequestPage
import com.finaxis.platform.member.application.status.MemberStatusRequestSearch
import com.finaxis.platform.member.application.status.MemberStatusRequestStore
import com.finaxis.platform.member.application.status.NewMemberStatusRequest
import com.finaxis.platform.member.application.status.QueuedMemberStatusRequest
import com.finaxis.platform.member.application.status.QueuedMemberStatusRequestPage
import com.finaxis.platform.member.domain.MemberStatus
import com.finaxis.platform.member.domain.MemberStatusChangeKind
import com.finaxis.platform.member.domain.MemberStatusRequestStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Status requests in PostgreSQL. Every statement is restricted to one tenant. */
@Component
class JooqMemberStatusRequestStore(
    private val dsl: DSLContext,
) : MemberStatusRequestStore {
    override fun insert(request: NewMemberStatusRequest): MemberStatusRequest? {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(MEMBER_STATUS_REQUEST)
            .set(MEMBER_STATUS_REQUEST.ORGANISATION_ID, request.organisationId)
            .set(MEMBER_STATUS_REQUEST.MEMBER_ID, request.memberId)
            .set(MEMBER_STATUS_REQUEST.KIND, request.kind.name)
            .set(MEMBER_STATUS_REQUEST.REASON, request.reason)
            .set(MEMBER_STATUS_REQUEST.STATUS, MemberStatusRequestStatus.PENDING.name)
            .set(MEMBER_STATUS_REQUEST.REQUESTED_BY, request.actorId)
            .set(MEMBER_STATUS_REQUEST.CREATED_AT, now)
            .set(MEMBER_STATUS_REQUEST.CREATED_BY, request.actorId)
            .set(MEMBER_STATUS_REQUEST.UPDATED_AT, now)
            .set(MEMBER_STATUS_REQUEST.UPDATED_BY, request.actorId)
            .onConflictDoNothing()
            .returning()
            .fetchOne()
            ?.toRequest()
    }

    override fun hasPending(
        organisationId: UUID,
        memberId: UUID,
    ): Boolean =
        dsl.fetchExists(
            MEMBER_STATUS_REQUEST,
            ofMemberCondition(organisationId, memberId)
                .and(MEMBER_STATUS_REQUEST.STATUS.eq(MemberStatusRequestStatus.PENDING.name)),
        )

    override fun pendingId(
        organisationId: UUID,
        memberId: UUID,
    ): UUID? =
        dsl
            .select(MEMBER_STATUS_REQUEST.ID)
            .from(MEMBER_STATUS_REQUEST)
            .where(ofMemberCondition(organisationId, memberId))
            .and(MEMBER_STATUS_REQUEST.STATUS.eq(MemberStatusRequestStatus.PENDING.name))
            .fetchOne(MEMBER_STATUS_REQUEST.ID)

    override fun lock(
        organisationId: UUID,
        memberId: UUID,
        requestId: UUID,
    ): MemberStatusRequest? =
        dsl
            .selectFrom(MEMBER_STATUS_REQUEST)
            .where(ofMemberCondition(organisationId, memberId))
            .and(MEMBER_STATUS_REQUEST.ID.eq(requestId))
            .forUpdate()
            .fetchOne { it.toRequest() }

    override fun decide(
        before: MemberStatusRequest,
        after: MemberStatusRequest,
        actorId: UUID,
    ): MemberStatusRequest =
        checkNotNull(
            dsl
                .update(MEMBER_STATUS_REQUEST)
                .set(MEMBER_STATUS_REQUEST.STATUS, after.status.name)
                .set(MEMBER_STATUS_REQUEST.DECIDED_BY, after.decidedBy)
                .set(
                    MEMBER_STATUS_REQUEST.DECIDED_AT,
                    after.decidedAt?.atOffset(ZoneOffset.UTC),
                ).set(MEMBER_STATUS_REQUEST.DECISION_REASON, after.decisionReason)
                .set(MEMBER_STATUS_REQUEST.UPDATED_AT, OffsetDateTime.now())
                .set(MEMBER_STATUS_REQUEST.UPDATED_BY, actorId)
                .set(MEMBER_STATUS_REQUEST.ROW_VERSION, MEMBER_STATUS_REQUEST.ROW_VERSION.plus(1))
                .where(MEMBER_STATUS_REQUEST.ORGANISATION_ID.eq(before.organisationId))
                .and(MEMBER_STATUS_REQUEST.ID.eq(before.id))
                .and(MEMBER_STATUS_REQUEST.ROW_VERSION.eq(before.rowVersion))
                .returning()
                .fetchOne(),
        ) { "The locked status request ${before.id} was not written." }
            .toRequest()

    override fun ofMember(
        organisationId: UUID,
        memberId: UUID,
        page: Int,
        size: Int,
    ): MemberStatusRequestPage {
        val condition = ofMemberCondition(organisationId, memberId)
        val items =
            dsl
                .selectFrom(MEMBER_STATUS_REQUEST)
                .where(condition)
                .orderBy(MEMBER_STATUS_REQUEST.ID.desc())
                .limit(size)
                .offset(page.toLong() * size)
                .fetch { it.toRequest() }
        return MemberStatusRequestPage(
            items,
            dsl.fetchCount(MEMBER_STATUS_REQUEST, condition).toLong(),
        )
    }

    override fun search(search: MemberStatusRequestSearch): QueuedMemberStatusRequestPage {
        var condition: Condition =
            MEMBER_STATUS_REQUEST.ORGANISATION_ID
                .eq(search.organisationId)
                // Inlined, so the partial index over the pending ones serves a generic plan too.
                .and(MEMBER_STATUS_REQUEST.STATUS.eq(DSL.inline(search.status.name)))
                .and(MEMBER.ERASED_AT.isNull)
        search.kind?.let { condition = condition.and(MEMBER_STATUS_REQUEST.KIND.eq(it.name)) }
        search.visibleBranchIds?.let { condition = condition.and(MEMBER.HOME_BRANCH_ID.`in`(it)) }
        val joined =
            MEMBER_STATUS_REQUEST
                .join(MEMBER)
                .on(MEMBER.ORGANISATION_ID.eq(MEMBER_STATUS_REQUEST.ORGANISATION_ID))
                .and(MEMBER.ID.eq(MEMBER_STATUS_REQUEST.MEMBER_ID))
        val items =
            dsl
                .select(
                    MEMBER_STATUS_REQUEST.asterisk(),
                    MEMBER.MEMBER_NUMBER,
                    MEMBER.DISPLAY_NAME,
                    MEMBER.STATUS,
                ).from(joined)
                .where(condition)
                .orderBy(MEMBER_STATUS_REQUEST.CREATED_AT, MEMBER_STATUS_REQUEST.ID)
                .limit(search.size)
                .offset(search.page.toLong() * search.size)
                .fetch { row ->
                    QueuedMemberStatusRequest(
                        row.into(MEMBER_STATUS_REQUEST).toRequest(),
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
        return QueuedMemberStatusRequestPage(items, total.toLong())
    }

    private fun ofMemberCondition(
        organisationId: UUID,
        memberId: UUID,
    ): Condition =
        MEMBER_STATUS_REQUEST.ORGANISATION_ID
            .eq(organisationId)
            .and(MEMBER_STATUS_REQUEST.MEMBER_ID.eq(memberId))

    private fun MemberStatusRequestRecord.toRequest(): MemberStatusRequest =
        MemberStatusRequest(
            id = checkNotNull(id),
            organisationId = checkNotNull(organisationId),
            memberId = checkNotNull(memberId),
            kind = MemberStatusChangeKind.valueOf(checkNotNull(kind)),
            status = MemberStatusRequestStatus.valueOf(checkNotNull(status)),
            reason = checkNotNull(reason),
            requestedBy = checkNotNull(requestedBy),
            requestedAt = checkNotNull(createdAt).toInstant(),
            rowVersion = checkNotNull(rowVersion),
            decidedBy = decidedBy,
            decidedAt = decidedAt?.toInstant(),
            decisionReason = decisionReason,
        )
}
