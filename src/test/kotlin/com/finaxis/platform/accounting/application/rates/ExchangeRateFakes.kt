package com.finaxis.platform.accounting.application.rates

import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.domain.ExchangeRateStatus
import com.finaxis.platform.accounting.domain.ExchangeRateToleranceStatus
import com.finaxis.platform.common.audit.AuditEvent
import com.finaxis.platform.common.audit.AuditEventRepository
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import java.time.OffsetDateTime
import java.util.UUID

/** An in-memory [ExchangeRateStore] that honours the same conditional updates the adapter does. */
internal class InMemoryExchangeRateStore : ExchangeRateStore {
    val rows = linkedMapOf<UUID, ExchangeRateSnapshot>()

    override fun insert(rate: NewExchangeRate): ExchangeRateSnapshot {
        val duplicate =
            rows.values.any {
                it.status == ExchangeRateStatus.PENDING &&
                    it.organisationId == rate.organisationId &&
                    it.currencyCode == rate.currencyCode &&
                    it.rateType == rate.rateType &&
                    it.rateDate == rate.rateDate
            }
        if (duplicate) {
            throw org.springframework.dao.DuplicateKeyException("uq_exchange_rate_pending")
        }
        val row =
            ExchangeRateSnapshot(
                id = UUID.randomUUID(),
                organisationId = rate.organisationId,
                currencyCode = rate.currencyCode,
                functionalCurrencyCode = rate.functionalCurrencyCode,
                rateType = rate.rateType,
                rateDate = rate.rateDate,
                functionalPerUnitRate = rate.functionalPerUnitRate,
                source = "MANUAL",
                status = ExchangeRateStatus.PENDING,
                proposedBy = rate.proposedBy,
                proposedAt = OffsetDateTime.now(),
                decidedBy = null,
                decidedAt = null,
                decisionReason = null,
                supersededByRateId = null,
                revokedBy = null,
                revokedAt = null,
                revocationReason = null,
                rowVersion = 0,
            )
        rows[row.id] = row
        return row
    }

    override fun findById(
        organisationId: UUID,
        rateId: UUID,
    ) = rows[rateId]?.takeIf { it.organisationId == organisationId }

    override fun lockForDecision(
        organisationId: UUID,
        rateId: UUID,
    ) = findById(organisationId, rateId)

    override fun decide(
        rate: ExchangeRateSnapshot,
        decision: ExchangeRateDecision,
    ): ExchangeRateSnapshot? {
        val current = rows[rate.id]
        if (current == null || current.status != ExchangeRateStatus.PENDING ||
            current.rowVersion != rate.rowVersion
        ) {
            return null
        }
        val decided =
            current.copy(
                status = decision.status,
                decidedBy = decision.decidedBy,
                decidedAt = OffsetDateTime.now(),
                decisionReason = decision.reason,
                rowVersion = current.rowVersion + 1,
            )
        rows[rate.id] = decided
        return decided
    }

    override fun lockApprovedFor(rate: ExchangeRateSnapshot) =
        rows.values.singleOrNull {
            it.status == ExchangeRateStatus.APPROVED &&
                it.organisationId == rate.organisationId &&
                it.currencyCode == rate.currencyCode &&
                it.rateType == rate.rateType &&
                it.rateDate == rate.rateDate
        }

    override fun supersede(
        approved: ExchangeRateSnapshot,
        successor: ExchangeRateSnapshot,
        actorId: UUID,
    ): Boolean {
        rows[approved.id] =
            approved.copy(
                status = ExchangeRateStatus.SUPERSEDED,
                supersededByRateId = successor.id,
                rowVersion = approved.rowVersion + 1,
            )
        return true
    }

    override fun revoke(
        approved: ExchangeRateSnapshot,
        revokedBy: UUID,
        reason: String,
    ): ExchangeRateSnapshot {
        val revoked =
            approved.copy(
                status = ExchangeRateStatus.REVOKED,
                revokedBy = revokedBy,
                revokedAt = OffsetDateTime.now(),
                revocationReason = reason,
                rowVersion = approved.rowVersion + 1,
            )
        rows[approved.id] = revoked
        return revoked
    }

    override fun list(
        organisationId: UUID,
        filter: ExchangeRateFilter,
        offset: Long,
        limit: Int,
    ) = rows.values
        .filter { it.organisationId == organisationId }
        .drop(offset.toInt())
        .take(limit)

    override fun count(
        organisationId: UUID,
        filter: ExchangeRateFilter,
    ) = rows.values.count { it.organisationId == organisationId }.toLong()
}

/** An in-memory [ExchangeRateToleranceStore], as [InMemoryExchangeRateStore] is for rates. */
internal class InMemoryExchangeRateToleranceStore : ExchangeRateToleranceStore {
    val rows = linkedMapOf<UUID, ExchangeRateToleranceSnapshot>()

    override fun insert(tolerance: NewExchangeRateTolerance): ExchangeRateToleranceSnapshot {
        val duplicate =
            rows.values.any {
                it.status == ExchangeRateToleranceStatus.PENDING &&
                    it.organisationId == tolerance.organisationId &&
                    it.currencyCode == tolerance.currencyCode
            }
        if (duplicate) {
            throw org.springframework.dao.DuplicateKeyException(
                "uq_exchange_rate_tolerance_pending",
            )
        }
        val row =
            ExchangeRateToleranceSnapshot(
                id = UUID.randomUUID(),
                organisationId = tolerance.organisationId,
                currencyCode = tolerance.currencyCode,
                toleranceBps = tolerance.toleranceBps,
                maxRateAgeDays = tolerance.maxRateAgeDays,
                status = ExchangeRateToleranceStatus.PENDING,
                proposedBy = tolerance.proposedBy,
                proposedAt = OffsetDateTime.now(),
                decidedBy = null,
                decidedAt = null,
                decisionReason = null,
                retiredBy = null,
                retiredAt = null,
                retirementReason = null,
                rowVersion = 0,
            )
        rows[row.id] = row
        return row
    }

    override fun findById(
        organisationId: UUID,
        toleranceId: UUID,
    ) = rows[toleranceId]?.takeIf { it.organisationId == organisationId }

    override fun lockForDecision(
        organisationId: UUID,
        toleranceId: UUID,
    ) = findById(organisationId, toleranceId)

    override fun lockApproved(
        organisationId: UUID,
        currencyCode: String?,
    ) = rows.values.singleOrNull {
        it.status == ExchangeRateToleranceStatus.APPROVED &&
            it.organisationId == organisationId &&
            it.currencyCode == currencyCode
    }

    override fun decide(
        tolerance: ExchangeRateToleranceSnapshot,
        decision: ExchangeRateToleranceDecision,
    ): ExchangeRateToleranceSnapshot? {
        val current = rows[tolerance.id]
        if (current == null || current.status != ExchangeRateToleranceStatus.PENDING) {
            return null
        }
        val decided =
            current.copy(
                status = decision.status,
                decidedBy = decision.decidedBy,
                decidedAt = OffsetDateTime.now(),
                decisionReason = decision.reason,
                rowVersion = current.rowVersion + 1,
            )
        rows[tolerance.id] = decided
        return decided
    }

    override fun retire(
        approved: ExchangeRateToleranceSnapshot,
        retiredBy: UUID,
        reason: String?,
    ): Boolean {
        rows[approved.id] =
            approved.copy(
                status = ExchangeRateToleranceStatus.RETIRED,
                retiredBy = retiredBy,
                retiredAt = OffsetDateTime.now(),
                retirementReason = reason,
                rowVersion = approved.rowVersion + 1,
            )
        return true
    }

    override fun list(
        organisationId: UUID,
        status: ExchangeRateToleranceStatus?,
        offset: Long,
        limit: Int,
    ) = rows.values
        .filter { it.organisationId == organisationId && (status == null || it.status == status) }
        .drop(offset.toInt())
        .take(limit)

    override fun count(
        organisationId: UUID,
        status: ExchangeRateToleranceStatus?,
    ) = rows.values
        .count {
            it.organisationId == organisationId && (status == null || it.status == status)
        }.toLong()
}

/** Collects the audit rows written, the refusals' included. */
internal class RecordingAudits : AuditEventRepository {
    val saved = mutableListOf<AuditEvent>()

    override fun save(event: AuditEvent) {
        saved += event
    }
}

/** A tenant whose functional currency is [currency]. */
internal fun tenantWithFunctionalCurrency(currency: String): AccountingTenantLookup =
    mock { on { functionalCurrencyOf(org.mockito.kotlin.any()) } doReturn currency }
