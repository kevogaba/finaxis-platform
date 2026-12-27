package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.rates.ApprovedExchangeRates
import com.finaxis.platform.accounting.application.rates.ExchangeRateDecision
import com.finaxis.platform.accounting.application.rates.ExchangeRateFilter
import com.finaxis.platform.accounting.application.rates.ExchangeRateSnapshot
import com.finaxis.platform.accounting.application.rates.ExchangeRateStore
import com.finaxis.platform.accounting.application.rates.NewExchangeRate
import com.finaxis.platform.accounting.domain.ExchangeRateStatus
import com.finaxis.platform.accounting.domain.ExchangeRateType
import com.finaxis.platform.jooq.tables.records.ExchangeRateRecord
import com.finaxis.platform.jooq.tables.references.EXCHANGE_RATE
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * The `exchange_rate` adapter behind [ExchangeRateStore] (`V53`, #444).
 *
 * Every statement carries the tenant predicate and the organisation of a snapshot is read from the
 * row, never echoed from the caller. A decision, a supersession and a revocation are `UPDATE`s
 * conditional on the row's status and version, so one written from a stale read changes nothing,
 * and they write only the columns `V53` and `V125` let the application role update.
 */
@Component
class JooqExchangeRateStore(
    private val dsl: DSLContext,
    private val clock: Clock,
) : ExchangeRateStore,
    ApprovedExchangeRates {
    override fun insert(rate: NewExchangeRate): ExchangeRateSnapshot {
        requireActiveTransaction("Recording a reference exchange rate")
        val now = OffsetDateTime.now(clock)
        return dsl
            .insertInto(EXCHANGE_RATE)
            .set(EXCHANGE_RATE.ORGANISATION_ID, rate.organisationId)
            .set(EXCHANGE_RATE.CURRENCY_CODE, rate.currencyCode)
            .set(EXCHANGE_RATE.FUNCTIONAL_CURRENCY_CODE, rate.functionalCurrencyCode)
            .set(EXCHANGE_RATE.RATE_TYPE, rate.rateType.name)
            .set(EXCHANGE_RATE.RATE_DATE, rate.rateDate)
            .set(EXCHANGE_RATE.FUNCTIONAL_PER_UNIT_RATE, rate.functionalPerUnitRate)
            .set(EXCHANGE_RATE.STATUS, ExchangeRateStatus.PENDING.name)
            .set(EXCHANGE_RATE.PROPOSED_BY, rate.proposedBy)
            .set(EXCHANGE_RATE.PROPOSED_AT, now)
            .set(EXCHANGE_RATE.CREATED_AT, now)
            .set(EXCHANGE_RATE.CREATED_BY, rate.proposedBy)
            .set(EXCHANGE_RATE.UPDATED_AT, now)
            .set(EXCHANGE_RATE.UPDATED_BY, rate.proposedBy)
            .returning()
            .fetchSingle()
            .let(::toSnapshot)
    }

    override fun findById(
        organisationId: UUID,
        rateId: UUID,
    ): ExchangeRateSnapshot? =
        dsl
            .selectFrom(EXCHANGE_RATE)
            .where(EXCHANGE_RATE.ORGANISATION_ID.eq(organisationId))
            .and(EXCHANGE_RATE.ID.eq(rateId))
            .fetchOne()
            ?.let(::toSnapshot)

    override fun lockForDecision(
        organisationId: UUID,
        rateId: UUID,
    ): ExchangeRateSnapshot? {
        requireActiveTransaction("Locking a reference exchange rate for a decision")
        return dsl
            .selectFrom(EXCHANGE_RATE)
            .where(EXCHANGE_RATE.ORGANISATION_ID.eq(organisationId))
            .and(EXCHANGE_RATE.ID.eq(rateId))
            .forUpdate()
            .fetchOne()
            ?.let(::toSnapshot)
    }

    override fun decide(
        rate: ExchangeRateSnapshot,
        decision: ExchangeRateDecision,
    ): ExchangeRateSnapshot? {
        requireActiveTransaction("Deciding a reference exchange rate")
        val now = OffsetDateTime.now(clock)
        return dsl
            .update(EXCHANGE_RATE)
            .set(EXCHANGE_RATE.STATUS, decision.status.name)
            .set(EXCHANGE_RATE.DECIDED_BY, decision.decidedBy)
            .set(EXCHANGE_RATE.DECIDED_AT, now)
            .set(EXCHANGE_RATE.DECISION_REASON, decision.reason)
            .set(EXCHANGE_RATE.UPDATED_AT, now)
            .set(EXCHANGE_RATE.UPDATED_BY, decision.decidedBy)
            .set(EXCHANGE_RATE.ROW_VERSION, rate.rowVersion + 1)
            .where(EXCHANGE_RATE.ORGANISATION_ID.eq(rate.organisationId))
            .and(EXCHANGE_RATE.ID.eq(rate.id))
            .and(EXCHANGE_RATE.STATUS.eq(ExchangeRateStatus.PENDING.name))
            .and(EXCHANGE_RATE.ROW_VERSION.eq(rate.rowVersion))
            .returning()
            .fetchOne()
            ?.let(::toSnapshot)
    }

    override fun lockApprovedFor(rate: ExchangeRateSnapshot): ExchangeRateSnapshot? {
        requireActiveTransaction("Locking the approved reference exchange rate of a key")
        return dsl
            .selectFrom(EXCHANGE_RATE)
            .where(EXCHANGE_RATE.ORGANISATION_ID.eq(rate.organisationId))
            .and(EXCHANGE_RATE.CURRENCY_CODE.eq(rate.currencyCode))
            .and(EXCHANGE_RATE.RATE_TYPE.eq(rate.rateType.name))
            .and(EXCHANGE_RATE.RATE_DATE.eq(rate.rateDate))
            .and(EXCHANGE_RATE.STATUS.eq(ExchangeRateStatus.APPROVED.name))
            .forUpdate()
            .fetchOne()
            ?.let(::toSnapshot)
    }

    override fun supersede(
        approved: ExchangeRateSnapshot,
        successor: ExchangeRateSnapshot,
        actorId: UUID,
    ): Boolean {
        requireActiveTransaction("Superseding a reference exchange rate")
        return dsl
            .update(EXCHANGE_RATE)
            .set(EXCHANGE_RATE.STATUS, ExchangeRateStatus.SUPERSEDED.name)
            .set(EXCHANGE_RATE.SUPERSEDED_BY_RATE_ID, successor.id)
            .set(EXCHANGE_RATE.UPDATED_AT, OffsetDateTime.now(clock))
            .set(EXCHANGE_RATE.UPDATED_BY, actorId)
            .set(EXCHANGE_RATE.ROW_VERSION, approved.rowVersion + 1)
            .where(EXCHANGE_RATE.ORGANISATION_ID.eq(approved.organisationId))
            .and(EXCHANGE_RATE.ID.eq(approved.id))
            .and(EXCHANGE_RATE.STATUS.eq(ExchangeRateStatus.APPROVED.name))
            .and(EXCHANGE_RATE.ROW_VERSION.eq(approved.rowVersion))
            .execute() == 1
    }

    override fun revoke(
        approved: ExchangeRateSnapshot,
        revokedBy: UUID,
        reason: String,
    ): ExchangeRateSnapshot? {
        requireActiveTransaction("Revoking a reference exchange rate")
        val now = OffsetDateTime.now(clock)
        return dsl
            .update(EXCHANGE_RATE)
            .set(EXCHANGE_RATE.STATUS, ExchangeRateStatus.REVOKED.name)
            .set(EXCHANGE_RATE.REVOKED_BY, revokedBy)
            .set(EXCHANGE_RATE.REVOKED_AT, now)
            .set(EXCHANGE_RATE.REVOCATION_REASON, reason)
            .set(EXCHANGE_RATE.UPDATED_AT, now)
            .set(EXCHANGE_RATE.UPDATED_BY, revokedBy)
            .set(EXCHANGE_RATE.ROW_VERSION, approved.rowVersion + 1)
            .where(EXCHANGE_RATE.ORGANISATION_ID.eq(approved.organisationId))
            .and(EXCHANGE_RATE.ID.eq(approved.id))
            .and(EXCHANGE_RATE.STATUS.eq(ExchangeRateStatus.APPROVED.name))
            .and(EXCHANGE_RATE.ROW_VERSION.eq(approved.rowVersion))
            .returning()
            .fetchOne()
            ?.let(::toSnapshot)
    }

    override fun approvedOn(
        organisationId: UUID,
        currencyCodes: Set<String>,
        rateType: ExchangeRateType,
        rateDate: LocalDate,
    ): Map<String, ExchangeRateSnapshot> =
        if (currencyCodes.isEmpty()) {
            emptyMap()
        } else {
            dsl
                .selectFrom(EXCHANGE_RATE)
                .where(EXCHANGE_RATE.ORGANISATION_ID.eq(organisationId))
                .and(EXCHANGE_RATE.CURRENCY_CODE.`in`(currencyCodes))
                .and(EXCHANGE_RATE.RATE_TYPE.eq(rateType.name))
                .and(EXCHANGE_RATE.RATE_DATE.eq(rateDate))
                .and(EXCHANGE_RATE.STATUS.eq(ExchangeRateStatus.APPROVED.name))
                .fetch()
                .map(::toSnapshot)
                .associateBy { it.currencyCode }
        }

    override fun list(
        organisationId: UUID,
        filter: ExchangeRateFilter,
        offset: Long,
        limit: Int,
    ): List<ExchangeRateSnapshot> =
        dsl
            .selectFrom(EXCHANGE_RATE)
            .where(conditions(organisationId, filter))
            .orderBy(EXCHANGE_RATE.PROPOSED_AT.desc(), EXCHANGE_RATE.ID.desc())
            .offset(offset)
            .limit(limit)
            .fetch()
            .map(::toSnapshot)

    override fun count(
        organisationId: UUID,
        filter: ExchangeRateFilter,
    ): Long = dsl.fetchCount(EXCHANGE_RATE, conditions(organisationId, filter)).toLong()

    private fun conditions(
        organisationId: UUID,
        filter: ExchangeRateFilter,
    ): Condition =
        listOfNotNull(
            EXCHANGE_RATE.ORGANISATION_ID.eq(organisationId),
            filter.currencyCode?.let { EXCHANGE_RATE.CURRENCY_CODE.eq(it) },
            filter.rateType?.let { EXCHANGE_RATE.RATE_TYPE.eq(it.name) },
            filter.status?.let { EXCHANGE_RATE.STATUS.eq(it.name) },
            filter.rateDateFrom?.let { EXCHANGE_RATE.RATE_DATE.ge(it) },
            filter.rateDateTo?.let { EXCHANGE_RATE.RATE_DATE.le(it) },
        ).fold(DSL.noCondition(), Condition::and)

    private fun toSnapshot(row: ExchangeRateRecord) =
        ExchangeRateSnapshot(
            id = checkNotNull(row.id),
            organisationId = checkNotNull(row.organisationId),
            currencyCode = checkNotNull(row.currencyCode),
            functionalCurrencyCode = checkNotNull(row.functionalCurrencyCode),
            rateType = ExchangeRateType.valueOf(checkNotNull(row.rateType)),
            rateDate = checkNotNull(row.rateDate),
            functionalPerUnitRate = checkNotNull(row.functionalPerUnitRate),
            source = checkNotNull(row.source),
            status = ExchangeRateStatus.valueOf(checkNotNull(row.status)),
            proposedBy = checkNotNull(row.proposedBy),
            proposedAt = checkNotNull(row.proposedAt),
            decidedBy = row.decidedBy,
            decidedAt = row.decidedAt,
            decisionReason = row.decisionReason,
            supersededByRateId = row.supersededByRateId,
            revokedBy = row.revokedBy,
            revokedAt = row.revokedAt,
            revocationReason = row.revocationReason,
            rowVersion = checkNotNull(row.rowVersion),
        )
}
