package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.TillSessionRecord
import com.finaxis.platform.jooq.tables.references.TILL_SESSION
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.till.Till
import com.finaxis.platform.payments.application.till.TillCount
import com.finaxis.platform.payments.application.till.TillReopening
import com.finaxis.platform.payments.application.till.TillSession
import com.finaxis.platform.payments.application.till.TillSessionStore
import com.finaxis.platform.payments.application.till.TillVariance
import com.finaxis.platform.payments.application.till.TillVarianceApproval
import com.finaxis.platform.payments.domain.CashCount
import com.finaxis.platform.payments.domain.TillSessionStatus
import com.finaxis.platform.payments.domain.TillVarianceStatus
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.JSONB
import org.jooq.impl.DSL
import org.springframework.aot.hint.annotation.RegisterReflectionForBinding
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper
import java.time.LocalDate
import java.util.UUID

/** `till_session` (`V114`); tenant-scoped throughout. */
@Component
@RegisterReflectionForBinding(CashCount::class)
@Suppress("TooManyFunctions") // One method per write and query of the port.
class JooqTillSessionStore(
    private val dsl: DSLContext,
) : TillSessionStore {
    override fun open(
        till: Till,
        tellerUserId: UUID,
        businessDate: LocalDate,
    ): TillSession {
        val now = DSL.currentOffsetDateTime()
        return dsl
            .insertInto(TILL_SESSION)
            .set(TILL_SESSION.ORGANISATION_ID, till.organisationId)
            .set(TILL_SESSION.TILL_ID, till.id)
            .set(TILL_SESSION.TELLER_USER_ID, tellerUserId)
            .set(TILL_SESSION.BUSINESS_DATE, businessDate)
            .set(TILL_SESSION.STATUS, TillSessionStatus.OPEN.name)
            .set(TILL_SESSION.OPENING_BALANCE, till.cashBalance)
            .set(TILL_SESSION.CREATED_AT, now)
            .set(TILL_SESSION.CREATED_BY, tellerUserId)
            .set(TILL_SESSION.UPDATED_AT, now)
            .set(TILL_SESSION.UPDATED_BY, tellerUserId)
            .returning()
            .fetchSingle()
            .toSession()
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): TillSession? {
        val query =
            dsl
                .selectFrom(TILL_SESSION)
                .where(TILL_SESSION.ORGANISATION_ID.eq(organisationId))
                .and(TILL_SESSION.ID.eq(id))
        return (if (forUpdate) query.forUpdate().fetchOne() else query.fetchOne())?.toSession()
    }

    override fun current(
        organisationId: UUID,
        tellerUserId: UUID,
        businessDate: LocalDate?,
    ): TillSession? {
        val live = TILL_SESSION.STATUS.ne(TillSessionStatus.CLOSED.name)
        val today =
            businessDate?.let { TILL_SESSION.BUSINESS_DATE.eq(it) } ?: DSL.falseCondition()
        return dsl
            .selectFrom(TILL_SESSION)
            .where(TILL_SESSION.ORGANISATION_ID.eq(organisationId))
            .and(TILL_SESSION.TELLER_USER_ID.eq(tellerUserId))
            .and(live.or(today))
            .orderBy(DSL.field(live).desc(), TILL_SESSION.BUSINESS_DATE.asc())
            .limit(1)
            .fetchOne { it.toSession() }
    }

    override fun lockLive(
        organisationId: UUID,
        tillIds: Set<UUID>,
    ): List<TillSession> =
        dsl
            .selectFrom(TILL_SESSION)
            .where(TILL_SESSION.ORGANISATION_ID.eq(organisationId))
            .and(TILL_SESSION.TILL_ID.`in`(tillIds))
            .and(TILL_SESSION.STATUS.ne(TillSessionStatus.CLOSED.name))
            .orderBy(TILL_SESSION.ID)
            .forUpdate()
            .fetch { it.toSession() }

    override fun hasLive(
        organisationId: UUID,
        tillId: UUID,
    ): Boolean =
        dsl.fetchExists(
            TILL_SESSION,
            TILL_SESSION.ORGANISATION_ID
                .eq(organisationId)
                .and(TILL_SESSION.TILL_ID.eq(tillId))
                .and(TILL_SESSION.STATUS.ne(TillSessionStatus.CLOSED.name)),
        )

    override fun list(
        organisationId: UUID,
        tillId: UUID,
        page: Int,
        size: Int,
    ): PaymentPage<TillSession> {
        val condition =
            TILL_SESSION.ORGANISATION_ID.eq(organisationId).and(TILL_SESSION.TILL_ID.eq(tillId))
        return PaymentPage(
            items =
                dsl
                    .selectFrom(TILL_SESSION)
                    .where(condition)
                    .orderBy(TILL_SESSION.BUSINESS_DATE.desc(), TILL_SESSION.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toSession() },
            totalItems = dsl.fetchCount(TILL_SESSION, condition).toLong(),
        )
    }

    override fun count(
        session: TillSession,
        count: TillCount,
        actorId: UUID,
    ): TillSession =
        write(
            session,
            TillSessionStatus.BALANCING,
            actorId,
            mapOf(
                TILL_SESSION.EXPECTED_CLOSING to count.expected,
                TILL_SESSION.COUNTED_CLOSING to count.counted,
                TILL_SESSION.DENOMINATION_COUNTS to encode(count.denominations),
                TILL_SESSION.VARIANCE to count.counted - count.expected,
                TILL_SESSION.VARIANCE_STATUS to count.variance?.status?.name,
                TILL_SESSION.VARIANCE_REASON to count.variance?.reason,
            ),
        )

    override fun approveVariance(
        session: TillSession,
        journalId: UUID,
        actorId: UUID,
    ): TillSession =
        write(
            session,
            session.status,
            actorId,
            mapOf(
                TILL_SESSION.VARIANCE_STATUS to TillVarianceStatus.APPROVED.name,
                TILL_SESSION.VARIANCE_DECIDED_BY to actorId,
                TILL_SESSION.VARIANCE_DECIDED_AT to DSL.currentOffsetDateTime(),
                TILL_SESSION.VARIANCE_SELF_APPROVED to (actorId == session.tellerUserId),
                TILL_SESSION.VARIANCE_JOURNAL_ID to journalId,
            ),
        )

    override fun unsettle(
        session: TillSession,
        actorId: UUID,
    ): TillSession =
        write(
            session,
            session.status,
            actorId,
            mapOf(
                TILL_SESSION.VARIANCE_STATUS to TillVarianceStatus.PENDING.name,
                TILL_SESSION.VARIANCE_DECIDED_BY to null,
                TILL_SESSION.VARIANCE_DECIDED_AT to null,
                TILL_SESSION.VARIANCE_SELF_APPROVED to false,
                TILL_SESSION.VARIANCE_JOURNAL_ID to null,
            ),
        )

    override fun resume(
        session: TillSession,
        actorId: UUID,
    ): TillSession = write(session, TillSessionStatus.OPEN, actorId, NO_COUNT)

    override fun close(
        session: TillSession,
        actorId: UUID,
    ): TillSession =
        write(
            session,
            TillSessionStatus.CLOSED,
            actorId,
            mapOf(TILL_SESSION.CLOSED_AT to DSL.currentOffsetDateTime()),
        )

    override fun reopen(
        session: TillSession,
        reason: String,
        actorId: UUID,
    ): TillSession =
        write(
            session,
            TillSessionStatus.OPEN,
            actorId,
            NO_COUNT +
                mapOf(
                    TILL_SESSION.CLOSED_AT to null,
                    TILL_SESSION.REOPENED_BY to actorId,
                    TILL_SESSION.REOPENED_AT to DSL.currentOffsetDateTime(),
                    TILL_SESSION.REOPEN_REASON to reason,
                ),
        )

    private fun write(
        session: TillSession,
        status: TillSessionStatus,
        actorId: UUID,
        values: Map<out Field<*>, Any?>,
    ): TillSession =
        checkNotNull(
            dsl
                .update(TILL_SESSION)
                .set(TILL_SESSION.STATUS, status.name)
                .set(values)
                .set(TILL_SESSION.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(TILL_SESSION.UPDATED_BY, actorId)
                .set(TILL_SESSION.ROW_VERSION, TILL_SESSION.ROW_VERSION.plus(1))
                .where(TILL_SESSION.ORGANISATION_ID.eq(session.organisationId))
                .and(TILL_SESSION.ID.eq(session.id))
                .and(TILL_SESSION.ROW_VERSION.eq(session.rowVersion))
                .returning()
                .fetchOne(),
        ) { "The locked till session was not written." }.toSession()

    private fun TillSessionRecord.toSession() =
        TillSession(
            id = checkNotNull(id),
            organisationId = checkNotNull(organisationId),
            tillId = checkNotNull(tillId),
            tellerUserId = checkNotNull(tellerUserId),
            businessDate = checkNotNull(businessDate),
            status = TillSessionStatus.valueOf(checkNotNull(status)),
            openingBalance = checkNotNull(openingBalance),
            openedAt = checkNotNull(createdAt).toInstant(),
            count = toCount(),
            reopening =
                reopenedBy?.let {
                    TillReopening(
                        by = it,
                        at = checkNotNull(reopenedAt).toInstant(),
                        reason = checkNotNull(reopenReason),
                    )
                },
            closedAt = closedAt?.toInstant(),
            rowVersion = checkNotNull(rowVersion),
        )

    private fun TillSessionRecord.toCount(): TillCount? =
        countedClosing?.let { counted ->
            TillCount(
                expected = checkNotNull(expectedClosing),
                counted = counted,
                denominations = decode(checkNotNull(denominationCounts)),
                variance =
                    varianceStatus?.let {
                        TillVariance(
                            amount = checkNotNull(variance),
                            status = TillVarianceStatus.valueOf(it),
                            reason = checkNotNull(varianceReason),
                            approval = toApproval(),
                        )
                    },
            )
        }

    private fun TillSessionRecord.toApproval(): TillVarianceApproval? =
        varianceDecidedBy?.let {
            TillVarianceApproval(
                by = it,
                at = checkNotNull(varianceDecidedAt).toInstant(),
                journalEntryId = checkNotNull(varianceJournalId),
                selfApproved = checkNotNull(varianceSelfApproved),
            )
        }

    private fun encode(counts: List<CashCount>): JSONB =
        JSONB.valueOf(mapper.writeValueAsString(counts))

    private fun decode(counts: JSONB): List<CashCount> =
        mapper.readValue(counts.data(), Array<CashCount>::class.java).toList()

    private companion object {
        /** What a session holds before it is counted, and again when its count is dropped. */
        val NO_COUNT: Map<Field<*>, Any?> =
            listOf(
                TILL_SESSION.EXPECTED_CLOSING,
                TILL_SESSION.COUNTED_CLOSING,
                TILL_SESSION.DENOMINATION_COUNTS,
                TILL_SESSION.VARIANCE,
                TILL_SESSION.VARIANCE_STATUS,
                TILL_SESSION.VARIANCE_DECIDED_BY,
                TILL_SESSION.VARIANCE_DECIDED_AT,
                TILL_SESSION.VARIANCE_REASON,
                TILL_SESSION.VARIANCE_JOURNAL_ID,
            ).associateWith { null } + (TILL_SESSION.VARIANCE_SELF_APPROVED to false)

        /** Its own mapper, so the API's JSON settings cannot change what a stored row means. */
        val mapper: JsonMapper = JsonMapper.builder().findAndAddModules().build()
    }
}
