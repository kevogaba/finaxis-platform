package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Where a request to close a fiscal period stands (#379, ADR 0048). `PENDING` until a person other
 * than the requester approves or rejects it, or the requester withdraws it; every other state is
 * terminal. `V47`'s `chk_fiscal_period_close_request_status` holds the same four.
 */
enum class FiscalPeriodCloseRequestStatus {
    /** Awaiting a decision; at most one per period (`uq_fiscal_period_close_request_pending`). */
    PENDING,

    /** Approved by a second person, whose approval ran the close. */
    APPROVED,

    /** Refused by a second person, with a reason. */
    REJECTED,

    /** Taken back by its requester. */
    WITHDRAWN,
}

/** One `fiscal_period_close_request` row, as read. */
data class FiscalPeriodCloseRequestSnapshot(
    val id: UUID,
    val period: FiscalPeriodKey,
    val status: FiscalPeriodCloseRequestStatus,
    val closeBeforePeriodEnd: Boolean,
    val requestReason: String,
    val requestedBy: UUID,
    val requestedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
    val rowVersion: Long,
)

/** What a new request records; the store stamps the times and the identifiers. */
data class NewFiscalPeriodCloseRequest(
    val period: FiscalPeriodKey,
    val closeBeforePeriodEnd: Boolean,
    val requestReason: String,
    val requestedBy: UUID,
)

/** The decision that ends a pending request. */
data class FiscalPeriodCloseRequestDecision(
    val status: FiscalPeriodCloseRequestStatus,
    val decidedBy: UUID,
    val decisionReason: String?,
) {
    init {
        require(status != FiscalPeriodCloseRequestStatus.PENDING) { "A decision ends PENDING." }
    }
}

/**
 * The `fiscal_period_close_request` port (#379, ADR 0048).
 *
 * Every locking or writing method requires an active transaction, and is meant to be called while
 * the caller holds the period's exclusive lock (`FiscalPeriodStateStore.lockForStateChange`):
 * ADR 0048 decision 7 takes the period first and the request second, so the requester a decision
 * is compared against cannot change between the check and the write. The production adapter is
 * [com.finaxis.platform.accounting.adapter.outbound.persistence.JooqFiscalPeriodCloseRequestStore].
 */
interface FiscalPeriodCloseRequestStore {
    /**
     * Inserts a `PENDING` request and returns it. A second pending request for the same period
     * violates `uq_fiscal_period_close_request_pending`; the caller checks [findPending] under the
     * period lock first, so that violation is a backstop, not the normal refusal.
     */
    fun insert(request: NewFiscalPeriodCloseRequest): FiscalPeriodCloseRequestSnapshot

    /** The period's `PENDING` request, without locking it; null when there is none. */
    fun findPending(period: FiscalPeriodKey): FiscalPeriodCloseRequestSnapshot?

    /** One request by id, tenant-scoped, without locking; null when the tenant has no such id. */
    fun findById(
        organisationId: UUID,
        requestId: UUID,
    ): FiscalPeriodCloseRequestSnapshot?

    /**
     * Takes the request row `FOR UPDATE` and returns its columns in the same statement; null when
     * the tenant has no such id.
     */
    fun lockForDecision(
        organisationId: UUID,
        requestId: UUID,
    ): FiscalPeriodCloseRequestSnapshot?

    /**
     * Ends [request], which the caller holds locked, with [decision]. Conditional on the row still
     * being `PENDING` at [FiscalPeriodCloseRequestSnapshot.rowVersion]; returns the decided row, or
     * null when that condition no longer held.
     */
    fun decide(
        request: FiscalPeriodCloseRequestSnapshot,
        decision: FiscalPeriodCloseRequestDecision,
    ): FiscalPeriodCloseRequestSnapshot?

    /** Up to [limit] of the period's requests, newest first, after skipping [offset]. */
    fun listForPeriod(
        period: FiscalPeriodKey,
        offset: Long,
        limit: Int,
    ): List<FiscalPeriodCloseRequestSnapshot>

    /** How many requests the period has, in every state. */
    fun countForPeriod(period: FiscalPeriodKey): Long
}
