package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.FiscalPeriodCloseRequestDecision
import com.finaxis.platform.accounting.application.FiscalPeriodCloseRequestSnapshot
import com.finaxis.platform.accounting.application.FiscalPeriodCloseRequestStatus
import com.finaxis.platform.accounting.application.FiscalPeriodCloseRequestStore
import com.finaxis.platform.accounting.application.NewFiscalPeriodCloseRequest
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.jooq.tables.records.FiscalPeriodCloseRequestRecord
import com.finaxis.platform.jooq.tables.references.FISCAL_PERIOD_CLOSE_REQUEST
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID

/**
 * The `fiscal_period_close_request` adapter behind [FiscalPeriodCloseRequestStore] (`V47`, #379).
 *
 * Every statement carries the tenant predicate, and the snapshot's organisation is read from the
 * row, never echoed from the caller, as [JooqFiscalPeriodStateStore] does. The lock is taken and
 * the columns projected in one statement ([lockForDecision]), and the decision is an `UPDATE`
 * conditional on `PENDING` and the row version, so a decision written from a stale read changes
 * nothing. The application role may update the decision columns only (`V47`'s column grant), which
 * is exactly what [decide] writes.
 */
@Component
class JooqFiscalPeriodCloseRequestStore(
    private val dsl: DSLContext,
    private val clock: Clock,
) : FiscalPeriodCloseRequestStore {
    override fun insert(request: NewFiscalPeriodCloseRequest): FiscalPeriodCloseRequestSnapshot {
        requireActiveTransaction("Recording a fiscal-period close request")
        val now = OffsetDateTime.now(clock)
        return dsl
            .insertInto(FISCAL_PERIOD_CLOSE_REQUEST)
            .set(FISCAL_PERIOD_CLOSE_REQUEST.ORGANISATION_ID, request.period.organisationId)
            .set(FISCAL_PERIOD_CLOSE_REQUEST.FISCAL_PERIOD_ID, request.period.fiscalPeriodId)
            .set(FISCAL_PERIOD_CLOSE_REQUEST.STATUS, FiscalPeriodCloseRequestStatus.PENDING.name)
            .set(FISCAL_PERIOD_CLOSE_REQUEST.CLOSE_BEFORE_PERIOD_END, request.closeBeforePeriodEnd)
            .set(FISCAL_PERIOD_CLOSE_REQUEST.REQUEST_REASON, request.requestReason)
            .set(FISCAL_PERIOD_CLOSE_REQUEST.REQUESTED_BY, request.requestedBy)
            .set(FISCAL_PERIOD_CLOSE_REQUEST.REQUESTED_AT, now)
            .set(FISCAL_PERIOD_CLOSE_REQUEST.CREATED_AT, now)
            .set(FISCAL_PERIOD_CLOSE_REQUEST.CREATED_BY, request.requestedBy)
            .set(FISCAL_PERIOD_CLOSE_REQUEST.UPDATED_AT, now)
            .set(FISCAL_PERIOD_CLOSE_REQUEST.UPDATED_BY, request.requestedBy)
            .returning()
            .fetchSingle()
            .let(::toSnapshot)
    }

    override fun findPending(period: FiscalPeriodKey): FiscalPeriodCloseRequestSnapshot? =
        dsl
            .selectFrom(FISCAL_PERIOD_CLOSE_REQUEST)
            .where(FISCAL_PERIOD_CLOSE_REQUEST.ORGANISATION_ID.eq(period.organisationId))
            .and(FISCAL_PERIOD_CLOSE_REQUEST.FISCAL_PERIOD_ID.eq(period.fiscalPeriodId))
            .and(FISCAL_PERIOD_CLOSE_REQUEST.STATUS.eq(FiscalPeriodCloseRequestStatus.PENDING.name))
            .fetchOne()
            ?.let(::toSnapshot)

    override fun findById(
        organisationId: UUID,
        requestId: UUID,
    ): FiscalPeriodCloseRequestSnapshot? =
        dsl
            .selectFrom(FISCAL_PERIOD_CLOSE_REQUEST)
            .where(FISCAL_PERIOD_CLOSE_REQUEST.ORGANISATION_ID.eq(organisationId))
            .and(FISCAL_PERIOD_CLOSE_REQUEST.ID.eq(requestId))
            .fetchOne()
            ?.let(::toSnapshot)

    override fun lockForDecision(
        organisationId: UUID,
        requestId: UUID,
    ): FiscalPeriodCloseRequestSnapshot? {
        requireActiveTransaction("Locking a fiscal-period close request for a decision")
        return dsl
            .selectFrom(FISCAL_PERIOD_CLOSE_REQUEST)
            .where(FISCAL_PERIOD_CLOSE_REQUEST.ORGANISATION_ID.eq(organisationId))
            .and(FISCAL_PERIOD_CLOSE_REQUEST.ID.eq(requestId))
            .forUpdate()
            .fetchOne()
            ?.let(::toSnapshot)
    }

    override fun decide(
        request: FiscalPeriodCloseRequestSnapshot,
        decision: FiscalPeriodCloseRequestDecision,
    ): FiscalPeriodCloseRequestSnapshot? {
        requireActiveTransaction("Deciding a fiscal-period close request")
        val now = OffsetDateTime.now(clock)
        return dsl
            .update(FISCAL_PERIOD_CLOSE_REQUEST)
            .set(FISCAL_PERIOD_CLOSE_REQUEST.STATUS, decision.status.name)
            .set(FISCAL_PERIOD_CLOSE_REQUEST.DECIDED_BY, decision.decidedBy)
            .set(FISCAL_PERIOD_CLOSE_REQUEST.DECIDED_AT, now)
            .set(FISCAL_PERIOD_CLOSE_REQUEST.DECISION_REASON, decision.decisionReason)
            .set(FISCAL_PERIOD_CLOSE_REQUEST.UPDATED_AT, now)
            .set(FISCAL_PERIOD_CLOSE_REQUEST.UPDATED_BY, decision.decidedBy)
            .set(FISCAL_PERIOD_CLOSE_REQUEST.ROW_VERSION, request.rowVersion + 1)
            .where(FISCAL_PERIOD_CLOSE_REQUEST.ORGANISATION_ID.eq(request.period.organisationId))
            .and(FISCAL_PERIOD_CLOSE_REQUEST.ID.eq(request.id))
            .and(FISCAL_PERIOD_CLOSE_REQUEST.STATUS.eq(FiscalPeriodCloseRequestStatus.PENDING.name))
            .and(FISCAL_PERIOD_CLOSE_REQUEST.ROW_VERSION.eq(request.rowVersion))
            .returning()
            .fetchOne()
            ?.let(::toSnapshot)
    }

    override fun listForPeriod(
        period: FiscalPeriodKey,
        offset: Long,
        limit: Int,
    ): List<FiscalPeriodCloseRequestSnapshot> =
        dsl
            .selectFrom(FISCAL_PERIOD_CLOSE_REQUEST)
            .where(FISCAL_PERIOD_CLOSE_REQUEST.ORGANISATION_ID.eq(period.organisationId))
            .and(FISCAL_PERIOD_CLOSE_REQUEST.FISCAL_PERIOD_ID.eq(period.fiscalPeriodId))
            .orderBy(
                FISCAL_PERIOD_CLOSE_REQUEST.REQUESTED_AT.desc(),
                FISCAL_PERIOD_CLOSE_REQUEST.ID.desc(),
            ).offset(offset)
            .limit(limit)
            .fetch()
            .map(::toSnapshot)

    override fun countForPeriod(period: FiscalPeriodKey): Long =
        dsl
            .fetchCount(
                FISCAL_PERIOD_CLOSE_REQUEST,
                FISCAL_PERIOD_CLOSE_REQUEST.ORGANISATION_ID
                    .eq(period.organisationId)
                    .and(FISCAL_PERIOD_CLOSE_REQUEST.FISCAL_PERIOD_ID.eq(period.fiscalPeriodId)),
            ).toLong()

    private fun toSnapshot(row: FiscalPeriodCloseRequestRecord) =
        FiscalPeriodCloseRequestSnapshot(
            id = checkNotNull(row.id),
            period =
                FiscalPeriodKey(
                    organisationId = checkNotNull(row.organisationId),
                    fiscalPeriodId = checkNotNull(row.fiscalPeriodId),
                ),
            status = FiscalPeriodCloseRequestStatus.valueOf(checkNotNull(row.status)),
            closeBeforePeriodEnd = checkNotNull(row.closeBeforePeriodEnd),
            requestReason = checkNotNull(row.requestReason),
            requestedBy = checkNotNull(row.requestedBy),
            requestedAt = checkNotNull(row.requestedAt),
            decidedBy = row.decidedBy,
            decidedAt = row.decidedAt,
            decisionReason = row.decisionReason,
            rowVersion = checkNotNull(row.rowVersion),
        )
}
