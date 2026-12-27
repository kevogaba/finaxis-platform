package com.finaxis.platform.accounting.application.rates

import com.finaxis.platform.accounting.domain.ExchangeRateToleranceStatus
import java.time.OffsetDateTime
import java.util.UUID

/**
 * One `exchange_rate_tolerance` row, as read (`V53`, #444). A null [currencyCode] is the tenant
 * default; a currency code is that currency's override.
 */
data class ExchangeRateToleranceSnapshot(
    val id: UUID,
    val organisationId: UUID,
    val currencyCode: String?,
    val toleranceBps: Int,
    val maxRateAgeDays: Int,
    val status: ExchangeRateToleranceStatus,
    val proposedBy: UUID,
    val proposedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
    val retiredBy: UUID?,
    val retiredAt: OffsetDateTime?,
    val retirementReason: String?,
    val rowVersion: Long,
)

/** What a new tolerance proposal records. */
data class NewExchangeRateTolerance(
    val organisationId: UUID,
    val currencyCode: String?,
    val toleranceBps: Int,
    val maxRateAgeDays: Int,
    val proposedBy: UUID,
)

/** The decision that ends a pending proposal; a rejection carries its [reason]. */
data class ExchangeRateToleranceDecision(
    val status: ExchangeRateToleranceStatus,
    val decidedBy: UUID,
    val reason: String?,
) {
    init {
        require(
            status != ExchangeRateToleranceStatus.PENDING &&
                status != ExchangeRateToleranceStatus.RETIRED,
        ) { "A decision ends PENDING with APPROVED, REJECTED or WITHDRAWN." }
    }
}

/**
 * The `exchange_rate_tolerance` port (#444, ADR 0054). Every locking or writing method requires an
 * active transaction. The production adapter is
 * [com.finaxis.platform.accounting.adapter.outbound.persistence.JooqExchangeRateToleranceStore].
 */
interface ExchangeRateToleranceStore {
    /**
     * Inserts a `PENDING` proposal and returns it. A second pending proposal for the same scope
     * violates `uq_exchange_rate_tolerance_pending`, which the service translates.
     */
    fun insert(tolerance: NewExchangeRateTolerance): ExchangeRateToleranceSnapshot

    /** One row by id, tenant-scoped, without locking; null when the tenant has no such id. */
    fun findById(
        organisationId: UUID,
        toleranceId: UUID,
    ): ExchangeRateToleranceSnapshot?

    /** Takes the row `FOR UPDATE` and returns its columns; null when the tenant has no such id. */
    fun lockForDecision(
        organisationId: UUID,
        toleranceId: UUID,
    ): ExchangeRateToleranceSnapshot?

    /**
     * The `APPROVED` row of the scope [currencyCode] names (null for the tenant default), taken
     * `FOR UPDATE`; null when none. At most one exists (`uq_exchange_rate_tolerance_approved`).
     */
    fun lockApproved(
        organisationId: UUID,
        currencyCode: String?,
    ): ExchangeRateToleranceSnapshot?

    /**
     * Ends [tolerance], which the caller holds locked, with [decision]. Conditional on the row
     * still being `PENDING` at its row version; returns the decided row, or null when that no
     * longer held.
     */
    fun decide(
        tolerance: ExchangeRateToleranceSnapshot,
        decision: ExchangeRateToleranceDecision,
    ): ExchangeRateToleranceSnapshot?

    /**
     * Retires [approved], which the caller holds locked, on behalf of [retiredBy], for [reason],
     * or none when an approved successor replaces it. Conditional on the row still being
     * `APPROVED` at its row version; false when that no longer held.
     */
    fun retire(
        approved: ExchangeRateToleranceSnapshot,
        retiredBy: UUID,
        reason: String?,
    ): Boolean

    /** Up to [limit] of the tenant's rows, optionally of one [status], newest proposal first. */
    fun list(
        organisationId: UUID,
        status: ExchangeRateToleranceStatus?,
        offset: Long,
        limit: Int,
    ): List<ExchangeRateToleranceSnapshot>

    /** How many of the tenant's rows there are, optionally of one [status]. */
    fun count(
        organisationId: UUID,
        status: ExchangeRateToleranceStatus?,
    ): Long
}
