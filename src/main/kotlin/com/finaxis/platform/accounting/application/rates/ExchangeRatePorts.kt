package com.finaxis.platform.accounting.application.rates

import com.finaxis.platform.accounting.domain.ExchangeRateStatus
import com.finaxis.platform.accounting.domain.ExchangeRateType
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** One `exchange_rate` row, as read (`V53`, #444). */
data class ExchangeRateSnapshot(
    val id: UUID,
    val organisationId: UUID,
    val currencyCode: String,
    val functionalCurrencyCode: String,
    val rateType: ExchangeRateType,
    val rateDate: LocalDate,
    val functionalPerUnitRate: BigDecimal,
    val source: String,
    val status: ExchangeRateStatus,
    val proposedBy: UUID,
    val proposedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
    val supersededByRateId: UUID?,
    val revokedBy: UUID?,
    val revokedAt: OffsetDateTime?,
    val revocationReason: String?,
    val rowVersion: Long,
)

/** What a new proposal records; the store stamps the times and the identifiers. */
data class NewExchangeRate(
    val organisationId: UUID,
    val currencyCode: String,
    val functionalCurrencyCode: String,
    val rateType: ExchangeRateType,
    val rateDate: LocalDate,
    val functionalPerUnitRate: BigDecimal,
    val proposedBy: UUID,
)

/** The decision that ends a pending proposal; a rejection carries its [reason]. */
data class ExchangeRateDecision(
    val status: ExchangeRateStatus,
    val decidedBy: UUID,
    val reason: String?,
) {
    init {
        require(status in DECISIONS) {
            "A decision ends PENDING with APPROVED, REJECTED or WITHDRAWN."
        }
    }

    private companion object {
        val DECISIONS =
            setOf(
                ExchangeRateStatus.APPROVED,
                ExchangeRateStatus.REJECTED,
                ExchangeRateStatus.WITHDRAWN,
            )
    }
}

/** What a listing narrows to; every field is optional and the tenant predicate is not. */
data class ExchangeRateFilter(
    val currencyCode: String? = null,
    val rateType: ExchangeRateType? = null,
    val status: ExchangeRateStatus? = null,
    val rateDateFrom: LocalDate? = null,
    val rateDateTo: LocalDate? = null,
)

/**
 * The approved reference rate as another module's computation reads it (ADR 0055 decision 1),
 * kept apart from [ExchangeRateStore], which is the lifecycle's write port. Served by
 * [com.finaxis.platform.accounting.adapter.outbound.persistence.JooqExchangeRateStore].
 */
interface ApprovedExchangeRates {
    /**
     * The `APPROVED` rows of [rateType] dated exactly [rateDate] for [currencyCodes], by currency:
     * the read period-end revaluation makes of the approved `CLOSING` rate (ADR 0055 decision 1).
     * At most one exists per currency (`uq_exchange_rate_approved`), so the answer is bounded by
     * the currencies asked for. Takes no lock.
     */
    fun approvedOn(
        organisationId: UUID,
        currencyCodes: Set<String>,
        rateType: ExchangeRateType,
        rateDate: LocalDate,
    ): Map<String, ExchangeRateSnapshot>
}

/**
 * The `exchange_rate` port (#444, ADR 0054). Every locking or writing method requires an active
 * transaction. The production adapter is
 * [com.finaxis.platform.accounting.adapter.outbound.persistence.JooqExchangeRateStore].
 */
@Suppress("TooManyFunctions") // One method per read or decision of a rate, as the other stores.
interface ExchangeRateStore {
    /**
     * Inserts a `PENDING` proposal and returns it. A second pending proposal for the same
     * currency, type and date violates `uq_exchange_rate_pending`, which the service translates.
     */
    fun insert(rate: NewExchangeRate): ExchangeRateSnapshot

    /** One rate by id, tenant-scoped, without locking; null when the tenant has no such id. */
    fun findById(
        organisationId: UUID,
        rateId: UUID,
    ): ExchangeRateSnapshot?

    /** Takes the row `FOR UPDATE` and returns its columns; null when the tenant has no such id. */
    fun lockForDecision(
        organisationId: UUID,
        rateId: UUID,
    ): ExchangeRateSnapshot?

    /**
     * Ends [rate], which the caller holds locked, with [decision]. Conditional on the row still
     * being `PENDING` at [ExchangeRateSnapshot.rowVersion]; returns the decided row, or null when
     * that condition no longer held.
     */
    fun decide(
        rate: ExchangeRateSnapshot,
        decision: ExchangeRateDecision,
    ): ExchangeRateSnapshot?

    /**
     * The `APPROVED` row sharing [rate]'s tenant, currency, type and date, taken `FOR UPDATE`;
     * null when none. At most one exists (`uq_exchange_rate_approved`).
     */
    fun lockApprovedFor(rate: ExchangeRateSnapshot): ExchangeRateSnapshot?

    /**
     * Moves [approved], which the caller holds locked, to `SUPERSEDED` by [successor] on behalf of
     * [actorId], leaving its own decision columns as they were. Conditional on the row still
     * being `APPROVED` at [ExchangeRateSnapshot.rowVersion]; false when that no longer held.
     */
    fun supersede(
        approved: ExchangeRateSnapshot,
        successor: ExchangeRateSnapshot,
        actorId: UUID,
    ): Boolean

    /**
     * Revokes [approved], which the caller holds locked, on behalf of [revokedBy] for [reason],
     * leaving its approval as it was. Conditional on the row still being `APPROVED` at
     * [ExchangeRateSnapshot.rowVersion]; returns the revoked row, or null when that no longer held.
     */
    fun revoke(
        approved: ExchangeRateSnapshot,
        revokedBy: UUID,
        reason: String,
    ): ExchangeRateSnapshot?

    /** Up to [limit] of the tenant's rates matching [filter], newest proposal first. */
    fun list(
        organisationId: UUID,
        filter: ExchangeRateFilter,
        offset: Long,
        limit: Int,
    ): List<ExchangeRateSnapshot>

    /** How many of the tenant's rates match [filter]. */
    fun count(
        organisationId: UUID,
        filter: ExchangeRateFilter,
    ): Long
}
