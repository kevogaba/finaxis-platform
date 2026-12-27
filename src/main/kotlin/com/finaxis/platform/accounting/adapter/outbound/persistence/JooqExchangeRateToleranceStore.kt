package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.rates.ExchangeRateToleranceDecision
import com.finaxis.platform.accounting.application.rates.ExchangeRateToleranceSnapshot
import com.finaxis.platform.accounting.application.rates.ExchangeRateToleranceStore
import com.finaxis.platform.accounting.application.rates.NewExchangeRateTolerance
import com.finaxis.platform.accounting.domain.ExchangeRateToleranceStatus
import com.finaxis.platform.jooq.tables.records.ExchangeRateToleranceRecord
import com.finaxis.platform.jooq.tables.references.EXCHANGE_RATE_TOLERANCE
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID

/**
 * The `exchange_rate_tolerance` adapter behind [ExchangeRateToleranceStore] (`V53`, #444).
 *
 * As [JooqExchangeRateStore]: the tenant predicate on every statement, and a decision or a
 * retirement conditional on the row's status and version, writing only the columns the application
 * role may update.
 */
@Component
class JooqExchangeRateToleranceStore(
    private val dsl: DSLContext,
    private val clock: Clock,
) : ExchangeRateToleranceStore {
    override fun insert(tolerance: NewExchangeRateTolerance): ExchangeRateToleranceSnapshot {
        requireActiveTransaction("Recording an exchange rate tolerance")
        val now = OffsetDateTime.now(clock)
        return dsl
            .insertInto(EXCHANGE_RATE_TOLERANCE)
            .set(EXCHANGE_RATE_TOLERANCE.ORGANISATION_ID, tolerance.organisationId)
            .set(EXCHANGE_RATE_TOLERANCE.CURRENCY_CODE, tolerance.currencyCode)
            .set(EXCHANGE_RATE_TOLERANCE.TOLERANCE_BPS, tolerance.toleranceBps)
            .set(EXCHANGE_RATE_TOLERANCE.MAX_RATE_AGE_DAYS, tolerance.maxRateAgeDays)
            .set(EXCHANGE_RATE_TOLERANCE.STATUS, ExchangeRateToleranceStatus.PENDING.name)
            .set(EXCHANGE_RATE_TOLERANCE.PROPOSED_BY, tolerance.proposedBy)
            .set(EXCHANGE_RATE_TOLERANCE.PROPOSED_AT, now)
            .set(EXCHANGE_RATE_TOLERANCE.CREATED_AT, now)
            .set(EXCHANGE_RATE_TOLERANCE.CREATED_BY, tolerance.proposedBy)
            .set(EXCHANGE_RATE_TOLERANCE.UPDATED_AT, now)
            .set(EXCHANGE_RATE_TOLERANCE.UPDATED_BY, tolerance.proposedBy)
            .returning()
            .fetchSingle()
            .let(::toSnapshot)
    }

    override fun findById(
        organisationId: UUID,
        toleranceId: UUID,
    ): ExchangeRateToleranceSnapshot? =
        dsl
            .selectFrom(EXCHANGE_RATE_TOLERANCE)
            .where(EXCHANGE_RATE_TOLERANCE.ORGANISATION_ID.eq(organisationId))
            .and(EXCHANGE_RATE_TOLERANCE.ID.eq(toleranceId))
            .fetchOne()
            ?.let(::toSnapshot)

    override fun lockForDecision(
        organisationId: UUID,
        toleranceId: UUID,
    ): ExchangeRateToleranceSnapshot? {
        requireActiveTransaction("Locking an exchange rate tolerance for a decision")
        return dsl
            .selectFrom(EXCHANGE_RATE_TOLERANCE)
            .where(EXCHANGE_RATE_TOLERANCE.ORGANISATION_ID.eq(organisationId))
            .and(EXCHANGE_RATE_TOLERANCE.ID.eq(toleranceId))
            .forUpdate()
            .fetchOne()
            ?.let(::toSnapshot)
    }

    override fun lockApproved(
        organisationId: UUID,
        currencyCode: String?,
    ): ExchangeRateToleranceSnapshot? {
        requireActiveTransaction("Locking the approved exchange rate tolerance of a scope")
        return dsl
            .selectFrom(EXCHANGE_RATE_TOLERANCE)
            .where(EXCHANGE_RATE_TOLERANCE.ORGANISATION_ID.eq(organisationId))
            .and(scope(currencyCode))
            .and(EXCHANGE_RATE_TOLERANCE.STATUS.eq(ExchangeRateToleranceStatus.APPROVED.name))
            .forUpdate()
            .fetchOne()
            ?.let(::toSnapshot)
    }

    override fun decide(
        tolerance: ExchangeRateToleranceSnapshot,
        decision: ExchangeRateToleranceDecision,
    ): ExchangeRateToleranceSnapshot? {
        requireActiveTransaction("Deciding an exchange rate tolerance")
        val now = OffsetDateTime.now(clock)
        return dsl
            .update(EXCHANGE_RATE_TOLERANCE)
            .set(EXCHANGE_RATE_TOLERANCE.STATUS, decision.status.name)
            .set(EXCHANGE_RATE_TOLERANCE.DECIDED_BY, decision.decidedBy)
            .set(EXCHANGE_RATE_TOLERANCE.DECIDED_AT, now)
            .set(EXCHANGE_RATE_TOLERANCE.DECISION_REASON, decision.reason)
            .set(EXCHANGE_RATE_TOLERANCE.UPDATED_AT, now)
            .set(EXCHANGE_RATE_TOLERANCE.UPDATED_BY, decision.decidedBy)
            .set(EXCHANGE_RATE_TOLERANCE.ROW_VERSION, tolerance.rowVersion + 1)
            .where(EXCHANGE_RATE_TOLERANCE.ORGANISATION_ID.eq(tolerance.organisationId))
            .and(EXCHANGE_RATE_TOLERANCE.ID.eq(tolerance.id))
            .and(EXCHANGE_RATE_TOLERANCE.STATUS.eq(ExchangeRateToleranceStatus.PENDING.name))
            .and(EXCHANGE_RATE_TOLERANCE.ROW_VERSION.eq(tolerance.rowVersion))
            .returning()
            .fetchOne()
            ?.let(::toSnapshot)
    }

    override fun retire(
        approved: ExchangeRateToleranceSnapshot,
        retiredBy: UUID,
        reason: String?,
    ): Boolean {
        requireActiveTransaction("Retiring an exchange rate tolerance")
        val now = OffsetDateTime.now(clock)
        return dsl
            .update(EXCHANGE_RATE_TOLERANCE)
            .set(EXCHANGE_RATE_TOLERANCE.STATUS, ExchangeRateToleranceStatus.RETIRED.name)
            .set(EXCHANGE_RATE_TOLERANCE.RETIRED_BY, retiredBy)
            .set(EXCHANGE_RATE_TOLERANCE.RETIRED_AT, now)
            .set(EXCHANGE_RATE_TOLERANCE.RETIREMENT_REASON, reason)
            .set(EXCHANGE_RATE_TOLERANCE.UPDATED_AT, now)
            .set(EXCHANGE_RATE_TOLERANCE.UPDATED_BY, retiredBy)
            .set(EXCHANGE_RATE_TOLERANCE.ROW_VERSION, approved.rowVersion + 1)
            .where(EXCHANGE_RATE_TOLERANCE.ORGANISATION_ID.eq(approved.organisationId))
            .and(EXCHANGE_RATE_TOLERANCE.ID.eq(approved.id))
            .and(EXCHANGE_RATE_TOLERANCE.STATUS.eq(ExchangeRateToleranceStatus.APPROVED.name))
            .and(EXCHANGE_RATE_TOLERANCE.ROW_VERSION.eq(approved.rowVersion))
            .execute() == 1
    }

    override fun list(
        organisationId: UUID,
        status: ExchangeRateToleranceStatus?,
        offset: Long,
        limit: Int,
    ): List<ExchangeRateToleranceSnapshot> =
        dsl
            .selectFrom(EXCHANGE_RATE_TOLERANCE)
            .where(EXCHANGE_RATE_TOLERANCE.ORGANISATION_ID.eq(organisationId))
            .and(statusIs(status))
            .orderBy(
                EXCHANGE_RATE_TOLERANCE.PROPOSED_AT.desc(),
                EXCHANGE_RATE_TOLERANCE.ID.desc(),
            ).offset(offset)
            .limit(limit)
            .fetch()
            .map(::toSnapshot)

    override fun count(
        organisationId: UUID,
        status: ExchangeRateToleranceStatus?,
    ): Long =
        dsl
            .fetchCount(
                EXCHANGE_RATE_TOLERANCE,
                EXCHANGE_RATE_TOLERANCE.ORGANISATION_ID
                    .eq(organisationId)
                    .and(statusIs(status)),
            ).toLong()

    /** The tenant default when [currencyCode] is null, that currency's override otherwise. */
    private fun scope(currencyCode: String?): Condition =
        if (currencyCode == null) {
            EXCHANGE_RATE_TOLERANCE.CURRENCY_CODE.isNull
        } else {
            EXCHANGE_RATE_TOLERANCE.CURRENCY_CODE.eq(currencyCode)
        }

    private fun statusIs(status: ExchangeRateToleranceStatus?): Condition =
        status?.let { EXCHANGE_RATE_TOLERANCE.STATUS.eq(it.name) }
            ?: DSL.noCondition()

    private fun toSnapshot(row: ExchangeRateToleranceRecord) =
        ExchangeRateToleranceSnapshot(
            id = checkNotNull(row.id),
            organisationId = checkNotNull(row.organisationId),
            currencyCode = row.currencyCode,
            toleranceBps = checkNotNull(row.toleranceBps),
            maxRateAgeDays = checkNotNull(row.maxRateAgeDays),
            status = ExchangeRateToleranceStatus.valueOf(checkNotNull(row.status)),
            proposedBy = checkNotNull(row.proposedBy),
            proposedAt = checkNotNull(row.proposedAt),
            decidedBy = row.decidedBy,
            decidedAt = row.decidedAt,
            decisionReason = row.decisionReason,
            retiredBy = row.retiredBy,
            retiredAt = row.retiredAt,
            retirementReason = row.retirementReason,
            rowVersion = checkNotNull(row.rowVersion),
        )
}
