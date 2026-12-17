package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.watch.BalanceWatchThresholdDecision
import com.finaxis.platform.accounting.application.watch.BalanceWatchThresholdSnapshot
import com.finaxis.platform.accounting.application.watch.BalanceWatchThresholdStore
import com.finaxis.platform.accounting.application.watch.NewBalanceWatchThreshold
import com.finaxis.platform.accounting.domain.BalanceWatchKind
import com.finaxis.platform.accounting.domain.BalanceWatchThresholdStatus
import com.finaxis.platform.jooq.tables.records.BalanceWatchThresholdRecord
import com.finaxis.platform.jooq.tables.references.BALANCE_WATCH_THRESHOLD
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID

/**
 * The `balance_watch_threshold` adapter behind [BalanceWatchThresholdStore] (`V56`, #449).
 *
 * As [JooqExchangeRateToleranceStore]: the tenant predicate on every statement, and a decision or a
 * supersession conditional on the row's status and version, writing only the columns the
 * application role may update.
 */
@Component
class JooqBalanceWatchThresholdStore(
    private val dsl: DSLContext,
    private val clock: Clock,
) : BalanceWatchThresholdStore {
    override fun insert(threshold: NewBalanceWatchThreshold): BalanceWatchThresholdSnapshot {
        requireActiveTransaction("Recording a balance watch threshold")
        val now = OffsetDateTime.now(clock)
        return dsl
            .insertInto(BALANCE_WATCH_THRESHOLD)
            .set(BALANCE_WATCH_THRESHOLD.ORGANISATION_ID, threshold.organisationId)
            .set(BALANCE_WATCH_THRESHOLD.WATCH_KIND, threshold.watchKind.name)
            .set(BALANCE_WATCH_THRESHOLD.THRESHOLD_AMOUNT, threshold.thresholdAmount)
            .set(BALANCE_WATCH_THRESHOLD.STATUS, BalanceWatchThresholdStatus.PENDING.name)
            .set(BALANCE_WATCH_THRESHOLD.PROPOSED_BY, threshold.proposedBy)
            .set(BALANCE_WATCH_THRESHOLD.PROPOSED_AT, now)
            .set(BALANCE_WATCH_THRESHOLD.CREATED_AT, now)
            .set(BALANCE_WATCH_THRESHOLD.CREATED_BY, threshold.proposedBy)
            .set(BALANCE_WATCH_THRESHOLD.UPDATED_AT, now)
            .set(BALANCE_WATCH_THRESHOLD.UPDATED_BY, threshold.proposedBy)
            .returning()
            .fetchSingle()
            .let(::toSnapshot)
    }

    override fun findById(
        organisationId: UUID,
        thresholdId: UUID,
    ): BalanceWatchThresholdSnapshot? =
        dsl
            .selectFrom(BALANCE_WATCH_THRESHOLD)
            .where(BALANCE_WATCH_THRESHOLD.ORGANISATION_ID.eq(organisationId))
            .and(BALANCE_WATCH_THRESHOLD.ID.eq(thresholdId))
            .fetchOne()
            ?.let(::toSnapshot)

    override fun lockForDecision(
        organisationId: UUID,
        thresholdId: UUID,
    ): BalanceWatchThresholdSnapshot? {
        requireActiveTransaction("Locking a balance watch threshold for a decision")
        return dsl
            .selectFrom(BALANCE_WATCH_THRESHOLD)
            .where(BALANCE_WATCH_THRESHOLD.ORGANISATION_ID.eq(organisationId))
            .and(BALANCE_WATCH_THRESHOLD.ID.eq(thresholdId))
            .forUpdate()
            .fetchOne()
            ?.let(::toSnapshot)
    }

    override fun lockApproved(
        organisationId: UUID,
        watchKind: BalanceWatchKind,
    ): BalanceWatchThresholdSnapshot? {
        requireActiveTransaction("Locking the approved balance watch threshold of a kind")
        return dsl
            .selectFrom(BALANCE_WATCH_THRESHOLD)
            .where(BALANCE_WATCH_THRESHOLD.ORGANISATION_ID.eq(organisationId))
            .and(BALANCE_WATCH_THRESHOLD.WATCH_KIND.eq(watchKind.name))
            .and(BALANCE_WATCH_THRESHOLD.STATUS.eq(BalanceWatchThresholdStatus.APPROVED.name))
            .forUpdate()
            .fetchOne()
            ?.let(::toSnapshot)
    }

    override fun decide(
        threshold: BalanceWatchThresholdSnapshot,
        decision: BalanceWatchThresholdDecision,
    ): BalanceWatchThresholdSnapshot? {
        requireActiveTransaction("Deciding a balance watch threshold")
        val now = OffsetDateTime.now(clock)
        return dsl
            .update(BALANCE_WATCH_THRESHOLD)
            .set(BALANCE_WATCH_THRESHOLD.STATUS, decision.status.name)
            .set(BALANCE_WATCH_THRESHOLD.DECIDED_BY, decision.decidedBy)
            .set(BALANCE_WATCH_THRESHOLD.DECIDED_AT, now)
            .set(BALANCE_WATCH_THRESHOLD.DECISION_REASON, decision.reason)
            .set(BALANCE_WATCH_THRESHOLD.UPDATED_AT, now)
            .set(BALANCE_WATCH_THRESHOLD.UPDATED_BY, decision.decidedBy)
            .set(BALANCE_WATCH_THRESHOLD.ROW_VERSION, threshold.rowVersion + 1)
            .where(BALANCE_WATCH_THRESHOLD.ORGANISATION_ID.eq(threshold.organisationId))
            .and(BALANCE_WATCH_THRESHOLD.ID.eq(threshold.id))
            .and(BALANCE_WATCH_THRESHOLD.STATUS.eq(BalanceWatchThresholdStatus.PENDING.name))
            .and(BALANCE_WATCH_THRESHOLD.ROW_VERSION.eq(threshold.rowVersion))
            .returning()
            .fetchOne()
            ?.let(::toSnapshot)
    }

    override fun supersede(
        approved: BalanceWatchThresholdSnapshot,
        supersededBy: UUID,
    ): Boolean {
        requireActiveTransaction("Superseding a balance watch threshold")
        return dsl
            .update(BALANCE_WATCH_THRESHOLD)
            .set(
                BALANCE_WATCH_THRESHOLD.STATUS,
                BalanceWatchThresholdStatus.SUPERSEDED.name,
            ).set(BALANCE_WATCH_THRESHOLD.UPDATED_AT, OffsetDateTime.now(clock))
            .set(BALANCE_WATCH_THRESHOLD.UPDATED_BY, supersededBy)
            .set(BALANCE_WATCH_THRESHOLD.ROW_VERSION, approved.rowVersion + 1)
            .where(BALANCE_WATCH_THRESHOLD.ORGANISATION_ID.eq(approved.organisationId))
            .and(BALANCE_WATCH_THRESHOLD.ID.eq(approved.id))
            .and(BALANCE_WATCH_THRESHOLD.STATUS.eq(BalanceWatchThresholdStatus.APPROVED.name))
            .and(BALANCE_WATCH_THRESHOLD.ROW_VERSION.eq(approved.rowVersion))
            .execute() == 1
    }

    override fun list(
        organisationId: UUID,
        status: BalanceWatchThresholdStatus?,
        offset: Long,
        limit: Int,
    ): List<BalanceWatchThresholdSnapshot> =
        dsl
            .selectFrom(BALANCE_WATCH_THRESHOLD)
            .where(BALANCE_WATCH_THRESHOLD.ORGANISATION_ID.eq(organisationId))
            .and(statusIs(status))
            .orderBy(
                BALANCE_WATCH_THRESHOLD.PROPOSED_AT.desc(),
                BALANCE_WATCH_THRESHOLD.ID.desc(),
            ).offset(offset)
            .limit(limit)
            .fetch()
            .map(::toSnapshot)

    override fun count(
        organisationId: UUID,
        status: BalanceWatchThresholdStatus?,
    ): Long =
        dsl
            .fetchCount(
                BALANCE_WATCH_THRESHOLD,
                BALANCE_WATCH_THRESHOLD.ORGANISATION_ID
                    .eq(organisationId)
                    .and(statusIs(status)),
            ).toLong()

    private fun statusIs(status: BalanceWatchThresholdStatus?): Condition =
        status?.let { BALANCE_WATCH_THRESHOLD.STATUS.eq(it.name) } ?: DSL.noCondition()

    private fun toSnapshot(row: BalanceWatchThresholdRecord) =
        BalanceWatchThresholdSnapshot(
            id = checkNotNull(row.id),
            organisationId = checkNotNull(row.organisationId),
            watchKind = BalanceWatchKind.valueOf(checkNotNull(row.watchKind)),
            thresholdAmount = checkNotNull(row.thresholdAmount),
            status = BalanceWatchThresholdStatus.valueOf(checkNotNull(row.status)),
            proposedBy = checkNotNull(row.proposedBy),
            proposedAt = checkNotNull(row.proposedAt),
            decidedBy = row.decidedBy,
            decidedAt = row.decidedAt,
            decisionReason = row.decisionReason,
            rowVersion = checkNotNull(row.rowVersion),
        )
}
