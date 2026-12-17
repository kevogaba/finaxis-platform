package com.finaxis.platform.accounting.application.watch

import com.finaxis.platform.accounting.domain.BalanceWatchKind
import com.finaxis.platform.accounting.domain.BalanceWatchThresholdStatus
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

/** One `balance_watch_threshold` row, as read (`V56`, #449). */
data class BalanceWatchThresholdSnapshot(
    val id: UUID,
    val organisationId: UUID,
    val watchKind: BalanceWatchKind,
    val thresholdAmount: BigDecimal,
    val status: BalanceWatchThresholdStatus,
    val proposedBy: UUID,
    val proposedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
    val rowVersion: Long,
)

/** What a new threshold proposal records. */
data class NewBalanceWatchThreshold(
    val organisationId: UUID,
    val watchKind: BalanceWatchKind,
    val thresholdAmount: BigDecimal,
    val proposedBy: UUID,
)

/** The decision that ends a pending proposal; a rejection carries its [reason]. */
data class BalanceWatchThresholdDecision(
    val status: BalanceWatchThresholdStatus,
    val decidedBy: UUID,
    val reason: String?,
) {
    init {
        require(
            status != BalanceWatchThresholdStatus.PENDING &&
                status != BalanceWatchThresholdStatus.SUPERSEDED,
        ) { "A decision ends PENDING with APPROVED, REJECTED or WITHDRAWN." }
    }
}

/**
 * The `balance_watch_threshold` port (#449). Every locking or writing method requires an active
 * transaction. The production adapter is
 * [com.finaxis.platform.accounting.adapter.outbound.persistence.JooqBalanceWatchThresholdStore].
 */
interface BalanceWatchThresholdStore {
    /**
     * Inserts a `PENDING` proposal and returns it. A second pending proposal for the same kind
     * violates `uq_balance_watch_threshold_pending`, which the service translates.
     */
    fun insert(threshold: NewBalanceWatchThreshold): BalanceWatchThresholdSnapshot

    /** One row by id, tenant-scoped, without locking; null when the tenant has no such id. */
    fun findById(
        organisationId: UUID,
        thresholdId: UUID,
    ): BalanceWatchThresholdSnapshot?

    /** Takes the row `FOR UPDATE` and returns its columns; null when the tenant has no such id. */
    fun lockForDecision(
        organisationId: UUID,
        thresholdId: UUID,
    ): BalanceWatchThresholdSnapshot?

    /**
     * The `APPROVED` row of [watchKind], taken `FOR UPDATE`; null when none. At most one exists
     * (`uq_balance_watch_threshold_approved`).
     */
    fun lockApproved(
        organisationId: UUID,
        watchKind: BalanceWatchKind,
    ): BalanceWatchThresholdSnapshot?

    /**
     * Ends [threshold], which the caller holds locked, with [decision]. Conditional on the row
     * still being `PENDING` at its row version; returns the decided row, or null when that no
     * longer held.
     */
    fun decide(
        threshold: BalanceWatchThresholdSnapshot,
        decision: BalanceWatchThresholdDecision,
    ): BalanceWatchThresholdSnapshot?

    /**
     * Supersedes [approved], which the caller holds locked, on behalf of [supersededBy].
     * Conditional on the row still being `APPROVED` at its row version; false when that no longer
     * held.
     */
    fun supersede(
        approved: BalanceWatchThresholdSnapshot,
        supersededBy: UUID,
    ): Boolean

    /** Up to [limit] of the tenant's rows, optionally of one [status], newest proposal first. */
    fun list(
        organisationId: UUID,
        status: BalanceWatchThresholdStatus?,
        offset: Long,
        limit: Int,
    ): List<BalanceWatchThresholdSnapshot>

    /** How many of the tenant's rows there are, optionally of one [status]. */
    fun count(
        organisationId: UUID,
        status: BalanceWatchThresholdStatus?,
    ): Long
}
