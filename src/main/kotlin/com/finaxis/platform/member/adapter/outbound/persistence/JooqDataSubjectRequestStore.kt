package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.DATA_SUBJECT_REQUEST
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.member.application.privacy.DataSubjectAnswer
import com.finaxis.platform.member.application.privacy.DataSubjectRequest
import com.finaxis.platform.member.application.privacy.DataSubjectRequestPage
import com.finaxis.platform.member.application.privacy.DataSubjectRequestSearch
import com.finaxis.platform.member.application.privacy.DataSubjectRequestStore
import com.finaxis.platform.member.application.privacy.NamedMember
import com.finaxis.platform.member.application.privacy.NewDataSubjectRequest
import com.finaxis.platform.member.domain.DataSubjectOutcome
import com.finaxis.platform.member.domain.DataSubjectRequestKind
import com.finaxis.platform.member.domain.DataSubjectRequestStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import com.finaxis.platform.jooq.tables.records.DataSubjectRequestRecord as RequestRow

/**
 * `data_subject_request` in PostgreSQL. Every statement is restricted to one tenant but
 * [openDeadlines], which the reminder reads for all of them and which returns counts and dates.
 */
@Component
class JooqDataSubjectRequestStore(
    private val dsl: DSLContext,
) : DataSubjectRequestStore {
    override fun named(
        organisationId: UUID,
        memberIds: Collection<UUID>,
    ): Map<UUID, NamedMember> =
        dsl
            .select(MEMBER.ID, MEMBER.MEMBER_NUMBER, MEMBER.DISPLAY_NAME)
            .from(MEMBER)
            .where(MEMBER.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER.ID.`in`(memberIds))
            .fetch()
            .associate {
                checkNotNull(it.value1()) to NamedMember(it.value2(), checkNotNull(it.value3()))
            }

    override fun insert(request: NewDataSubjectRequest): DataSubjectRequest {
        val now = OffsetDateTime.now()
        val row =
            dsl
                .insertInto(DATA_SUBJECT_REQUEST)
                .set(DATA_SUBJECT_REQUEST.ORGANISATION_ID, request.organisationId)
                .set(DATA_SUBJECT_REQUEST.MEMBER_ID, request.memberId)
                .set(DATA_SUBJECT_REQUEST.KIND, request.kind.name)
                .set(DATA_SUBJECT_REQUEST.RECEIVED_ON, request.receivedOn)
                .set(DATA_SUBJECT_REQUEST.DUE_ON, request.dueOn)
                .set(DATA_SUBJECT_REQUEST.STATUS, DataSubjectRequestStatus.OPEN.name)
                .set(DATA_SUBJECT_REQUEST.CREATED_AT, now)
                .set(DATA_SUBJECT_REQUEST.CREATED_BY, request.createdBy)
                .set(DATA_SUBJECT_REQUEST.UPDATED_AT, now)
                .set(DATA_SUBJECT_REQUEST.UPDATED_BY, request.createdBy)
                .returning()
                .fetchOne()
        return request(checkNotNull(row))
    }

    override fun find(
        organisationId: UUID,
        requestId: UUID,
    ): DataSubjectRequest? =
        dsl
            .selectFrom(DATA_SUBJECT_REQUEST)
            .where(one(organisationId, requestId))
            .fetchOne()
            ?.let(::request)

    override fun lock(
        organisationId: UUID,
        requestId: UUID,
    ): DataSubjectRequest? =
        dsl
            .selectFrom(DATA_SUBJECT_REQUEST)
            .where(one(organisationId, requestId))
            .forUpdate()
            .fetchOne()
            ?.let(::request)

    override fun lockOpenOfMember(
        organisationId: UUID,
        memberId: UUID,
        skipLocked: Boolean,
    ): List<DataSubjectRequest> {
        val query =
            dsl
                .selectFrom(DATA_SUBJECT_REQUEST)
                .where(DATA_SUBJECT_REQUEST.ORGANISATION_ID.eq(organisationId))
                .and(DATA_SUBJECT_REQUEST.MEMBER_ID.eq(memberId))
                .and(DATA_SUBJECT_REQUEST.STATUS.eq(DataSubjectRequestStatus.OPEN.name))
                .orderBy(DATA_SUBJECT_REQUEST.ID)
                .forUpdate()
        return if (skipLocked) query.skipLocked().fetch(::request) else query.fetch(::request)
    }

    override fun answer(
        request: DataSubjectRequest,
        answer: DataSubjectAnswer,
    ): DataSubjectRequest {
        val now = OffsetDateTime.now()
        val row =
            dsl
                .update(DATA_SUBJECT_REQUEST)
                .set(DATA_SUBJECT_REQUEST.STATUS, answer.status.name)
                .set(DATA_SUBJECT_REQUEST.OUTCOME_CODE, answer.outcomeCode?.name)
                .set(DATA_SUBJECT_REQUEST.REFUSAL_REASON, answer.refusalReason)
                .set(DATA_SUBJECT_REQUEST.COMPLETED_BY, answer.actorId)
                .set(DATA_SUBJECT_REQUEST.COMPLETED_AT, now)
                .set(DATA_SUBJECT_REQUEST.UPDATED_AT, now)
                .set(DATA_SUBJECT_REQUEST.UPDATED_BY, answer.actorId)
                .set(
                    DATA_SUBJECT_REQUEST.ROW_VERSION,
                    DATA_SUBJECT_REQUEST.ROW_VERSION.plus(1),
                ).where(one(request.organisationId, request.id))
                .returning()
                .fetchOne()
        return request(checkNotNull(row))
    }

    override fun search(search: DataSubjectRequestSearch): DataSubjectRequestPage {
        var where: Condition =
            DATA_SUBJECT_REQUEST.ORGANISATION_ID.eq(search.organisationId)
        search.status?.let { where = where.and(DATA_SUBJECT_REQUEST.STATUS.eq(it.name)) }
        search.memberId?.let { where = where.and(DATA_SUBJECT_REQUEST.MEMBER_ID.eq(it)) }
        search.overdueBefore?.let {
            where =
                where
                    .and(DATA_SUBJECT_REQUEST.STATUS.eq(DataSubjectRequestStatus.OPEN.name))
                    .and(DATA_SUBJECT_REQUEST.DUE_ON.lt(it))
        }
        return DataSubjectRequestPage(
            items =
                dsl
                    .selectFrom(DATA_SUBJECT_REQUEST)
                    .where(where)
                    .orderBy(
                        DATA_SUBJECT_REQUEST.DUE_ON.asc().nullsLast(),
                        DATA_SUBJECT_REQUEST.ID,
                    ).limit(search.size)
                    .offset(search.page.toLong() * search.size)
                    .fetch(::request),
            totalItems = dsl.fetchCount(DATA_SUBJECT_REQUEST, where).toLong(),
        )
    }

    override fun ofMember(
        organisationId: UUID,
        memberId: UUID,
    ): List<DataSubjectRequest> =
        dsl
            .selectFrom(DATA_SUBJECT_REQUEST)
            .where(DATA_SUBJECT_REQUEST.ORGANISATION_ID.eq(organisationId))
            .and(DATA_SUBJECT_REQUEST.MEMBER_ID.eq(memberId))
            .orderBy(DATA_SUBJECT_REQUEST.ID.desc())
            .fetch(::request)

    override fun openDeadlines(): Map<UUID, Map<LocalDate, Int>> {
        val count = DSL.count()
        return dsl
            .select(
                DATA_SUBJECT_REQUEST.ORGANISATION_ID,
                DATA_SUBJECT_REQUEST.DUE_ON,
                count,
            ).from(DATA_SUBJECT_REQUEST)
            .where(DATA_SUBJECT_REQUEST.STATUS.eq(DataSubjectRequestStatus.OPEN.name))
            .and(DATA_SUBJECT_REQUEST.DUE_ON.isNotNull)
            .groupBy(DATA_SUBJECT_REQUEST.ORGANISATION_ID, DATA_SUBJECT_REQUEST.DUE_ON)
            .fetch()
            .groupBy { checkNotNull(it.value1()) }
            .mapValues { (_, rows) ->
                rows.associate { checkNotNull(it.value2()) to it.value3() }
            }
    }

    private fun one(
        organisationId: UUID,
        requestId: UUID,
    ): Condition =
        DATA_SUBJECT_REQUEST.ORGANISATION_ID
            .eq(organisationId)
            .and(DATA_SUBJECT_REQUEST.ID.eq(requestId))

    private fun request(row: RequestRow) =
        DataSubjectRequest(
            id = checkNotNull(row.id),
            organisationId = checkNotNull(row.organisationId),
            memberId = checkNotNull(row.memberId),
            kind = DataSubjectRequestKind.valueOf(checkNotNull(row.kind)),
            receivedOn = checkNotNull(row.receivedOn),
            dueOn = row.dueOn,
            status = DataSubjectRequestStatus.valueOf(checkNotNull(row.status)),
            outcomeCode = row.outcomeCode?.let(DataSubjectOutcome::valueOf),
            refusalReason = row.refusalReason,
            createdBy = checkNotNull(row.createdBy),
            completedBy = row.completedBy,
            completedAt = row.completedAt?.toInstant(),
            rowVersion = checkNotNull(row.rowVersion),
        )
}
