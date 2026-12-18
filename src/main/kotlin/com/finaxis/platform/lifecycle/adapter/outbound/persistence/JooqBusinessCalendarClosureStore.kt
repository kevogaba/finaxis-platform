package com.finaxis.platform.lifecycle.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.BusinessCalendarClosureRecord
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.BUSINESS_CALENDAR_CLOSURE
import com.finaxis.platform.lifecycle.application.calendar.BusinessCalendarClosure
import com.finaxis.platform.lifecycle.application.calendar.BusinessCalendarClosureStore
import com.finaxis.platform.lifecycle.application.calendar.ClosureFilter
import com.finaxis.platform.lifecycle.application.calendar.MAXIMUM_PAGE_SIZE
import com.finaxis.platform.lifecycle.application.calendar.NewClosure
import com.finaxis.platform.lifecycle.domain.ClosureStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.LocalDate
import java.util.UUID

/**
 * The `business_calendar_closure` adapter behind [BusinessCalendarClosureStore] (`V62`, #507).
 *
 * As [JooqExchangeRateToleranceStore]: every statement names the organisation, and a decision or a
 * cancellation is guarded on the status it leaves from. The branch key is the generated column, so
 * the tenant-wide closure is the all-zero UUID and the unique indexes see one value for it. Writes
 * set the timestamps to `DSL.currentOffsetDateTime()` and bump `row_version`.
 */
@Component
class JooqBusinessCalendarClosureStore(
    private val dsl: DSLContext,
) : BusinessCalendarClosureStore {
    override fun insert(closure: NewClosure): BusinessCalendarClosure =
        dsl
            .insertInto(BUSINESS_CALENDAR_CLOSURE)
            .set(BUSINESS_CALENDAR_CLOSURE.ORGANISATION_ID, closure.organisationId)
            .set(BUSINESS_CALENDAR_CLOSURE.BRANCH_ID, closure.branchId)
            .set(BUSINESS_CALENDAR_CLOSURE.CLOSURE_DATE, closure.closureDate)
            .set(BUSINESS_CALENDAR_CLOSURE.REASON, closure.reason)
            .set(BUSINESS_CALENDAR_CLOSURE.STATUS, ClosureStatus.PENDING.name)
            .set(BUSINESS_CALENDAR_CLOSURE.PROPOSED_BY, closure.proposedBy)
            .set(BUSINESS_CALENDAR_CLOSURE.PROPOSED_AT, DSL.currentOffsetDateTime())
            .set(BUSINESS_CALENDAR_CLOSURE.CREATED_AT, DSL.currentOffsetDateTime())
            .set(BUSINESS_CALENDAR_CLOSURE.CREATED_BY, closure.proposedBy)
            .set(BUSINESS_CALENDAR_CLOSURE.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(BUSINESS_CALENDAR_CLOSURE.UPDATED_BY, closure.proposedBy)
            .returning()
            .fetchSingle()
            .let(::toClosure)

    override fun approvedExists(
        organisationId: UUID,
        branchId: UUID?,
        closureDate: LocalDate,
    ): Boolean =
        dsl.fetchExists(
            dsl
                .selectOne()
                .from(BUSINESS_CALENDAR_CLOSURE)
                .where(BUSINESS_CALENDAR_CLOSURE.ORGANISATION_ID.eq(organisationId))
                .and(BUSINESS_CALENDAR_CLOSURE.BRANCH_KEY.eq(branchKey(branchId)))
                .and(BUSINESS_CALENDAR_CLOSURE.CLOSURE_DATE.eq(closureDate))
                .and(BUSINESS_CALENDAR_CLOSURE.STATUS.eq(ClosureStatus.APPROVED.name)),
        )

    override fun findById(
        organisationId: UUID,
        id: UUID,
    ): BusinessCalendarClosure? =
        dsl
            .selectFrom(BUSINESS_CALENDAR_CLOSURE)
            .where(BUSINESS_CALENDAR_CLOSURE.ORGANISATION_ID.eq(organisationId))
            .and(BUSINESS_CALENDAR_CLOSURE.ID.eq(id))
            .fetchOne()
            ?.let(::toClosure)

    override fun lockById(
        organisationId: UUID,
        id: UUID,
    ): BusinessCalendarClosure? {
        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "Locking a business calendar closure requires an active transaction."
        }
        return dsl
            .selectFrom(BUSINESS_CALENDAR_CLOSURE)
            .where(BUSINESS_CALENDAR_CLOSURE.ORGANISATION_ID.eq(organisationId))
            .and(BUSINESS_CALENDAR_CLOSURE.ID.eq(id))
            .forUpdate()
            .fetchOne()
            ?.let(::toClosure)
    }

    override fun decide(
        row: BusinessCalendarClosure,
        status: ClosureStatus,
        actorId: UUID,
        reason: String?,
    ): BusinessCalendarClosure? {
        require(status in DECIDED_STATUSES) {
            "A closure is decided as APPROVED, REJECTED or WITHDRAWN."
        }
        require((status == ClosureStatus.REJECTED) == (reason != null)) {
            "A closure's decision reason is recorded exactly when it is rejected."
        }
        return dsl
            .update(BUSINESS_CALENDAR_CLOSURE)
            .set(BUSINESS_CALENDAR_CLOSURE.STATUS, status.name)
            .set(BUSINESS_CALENDAR_CLOSURE.DECIDED_BY, actorId)
            .set(BUSINESS_CALENDAR_CLOSURE.DECIDED_AT, DSL.currentOffsetDateTime())
            .set(BUSINESS_CALENDAR_CLOSURE.DECISION_REASON, reason)
            .set(BUSINESS_CALENDAR_CLOSURE.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(BUSINESS_CALENDAR_CLOSURE.UPDATED_BY, actorId)
            .set(BUSINESS_CALENDAR_CLOSURE.ROW_VERSION, nextVersion())
            .where(BUSINESS_CALENDAR_CLOSURE.ORGANISATION_ID.eq(row.organisationId))
            .and(BUSINESS_CALENDAR_CLOSURE.ID.eq(row.id))
            .and(BUSINESS_CALENDAR_CLOSURE.STATUS.eq(ClosureStatus.PENDING.name))
            .returning()
            .fetchOne()
            ?.let(::toClosure)
    }

    override fun cancel(
        row: BusinessCalendarClosure,
        actorId: UUID,
        reason: String,
    ): BusinessCalendarClosure? =
        dsl
            .update(BUSINESS_CALENDAR_CLOSURE)
            .set(BUSINESS_CALENDAR_CLOSURE.STATUS, ClosureStatus.CANCELLED.name)
            .set(BUSINESS_CALENDAR_CLOSURE.CANCELLED_BY, actorId)
            .set(BUSINESS_CALENDAR_CLOSURE.CANCELLED_AT, DSL.currentOffsetDateTime())
            .set(BUSINESS_CALENDAR_CLOSURE.CANCELLATION_REASON, reason)
            .set(BUSINESS_CALENDAR_CLOSURE.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(BUSINESS_CALENDAR_CLOSURE.UPDATED_BY, actorId)
            .set(BUSINESS_CALENDAR_CLOSURE.ROW_VERSION, nextVersion())
            .where(BUSINESS_CALENDAR_CLOSURE.ORGANISATION_ID.eq(row.organisationId))
            .and(BUSINESS_CALENDAR_CLOSURE.ID.eq(row.id))
            .and(BUSINESS_CALENDAR_CLOSURE.STATUS.eq(ClosureStatus.APPROVED.name))
            .returning()
            .fetchOne()
            ?.let(::toClosure)

    override fun search(filter: ClosureFilter): List<BusinessCalendarClosure> {
        require(filter.size in 1..MAXIMUM_PAGE_SIZE && filter.page >= 0) {
            "A page is non-negative and a page size is between 1 and $MAXIMUM_PAGE_SIZE."
        }
        return dsl
            .selectFrom(BUSINESS_CALENDAR_CLOSURE)
            .where(filterCondition(filter))
            .orderBy(
                BUSINESS_CALENDAR_CLOSURE.CLOSURE_DATE.asc(),
                BUSINESS_CALENDAR_CLOSURE.ID.asc(),
            ).limit(filter.size)
            .offset(filter.page.toLong() * filter.size)
            .fetch()
            .map(::toClosure)
    }

    override fun count(filter: ClosureFilter): Long =
        dsl.fetchCount(BUSINESS_CALENDAR_CLOSURE, filterCondition(filter)).toLong()

    override fun branchExists(
        organisationId: UUID,
        branchId: UUID,
    ): Boolean =
        dsl.fetchExists(
            dsl
                .selectOne()
                .from(BRANCH)
                .where(BRANCH.ORGANISATION_ID.eq(organisationId))
                .and(BRANCH.ID.eq(branchId)),
        )

    override fun approvedDates(
        organisationId: UUID,
        branchId: UUID?,
        window: ClosedRange<LocalDate>,
    ): Set<LocalDate> =
        dsl
            .select(BUSINESS_CALENDAR_CLOSURE.CLOSURE_DATE)
            .from(BUSINESS_CALENDAR_CLOSURE)
            .where(BUSINESS_CALENDAR_CLOSURE.ORGANISATION_ID.eq(organisationId))
            .and(BUSINESS_CALENDAR_CLOSURE.STATUS.eq(ClosureStatus.APPROVED.name))
            .and(BUSINESS_CALENDAR_CLOSURE.BRANCH_KEY.`in`(listOfNotNull(NO_BRANCH, branchId)))
            .and(BUSINESS_CALENDAR_CLOSURE.CLOSURE_DATE.between(window.start, window.endInclusive))
            .fetch(BUSINESS_CALENDAR_CLOSURE.CLOSURE_DATE)
            .filterNotNull()
            .toSet()

    private fun filterCondition(filter: ClosureFilter): Condition {
        val visible = filter.visibleBranchIds
        return DSL.and(
            listOfNotNull(
                BUSINESS_CALENDAR_CLOSURE.ORGANISATION_ID.eq(filter.organisationId),
                visible?.let {
                    BUSINESS_CALENDAR_CLOSURE.BRANCH_ID.isNull
                        .or(BUSINESS_CALENDAR_CLOSURE.BRANCH_ID.`in`(it))
                },
                filter.branchId?.let { BUSINESS_CALENDAR_CLOSURE.BRANCH_ID.eq(it) },
                filter.status?.let { BUSINESS_CALENDAR_CLOSURE.STATUS.eq(it.name) },
                filter.from?.let { BUSINESS_CALENDAR_CLOSURE.CLOSURE_DATE.greaterOrEqual(it) },
                filter.to?.let { BUSINESS_CALENDAR_CLOSURE.CLOSURE_DATE.lessOrEqual(it) },
            ),
        )
    }

    /** The generated branch key of a scope: the all-zero UUID for the tenant-wide closure. */
    private fun branchKey(branchId: UUID?): UUID = branchId ?: NO_BRANCH

    /** The row version after one more write, computed by the statement from the stored value. */
    private fun nextVersion() = BUSINESS_CALENDAR_CLOSURE.ROW_VERSION.plus(1)

    private fun toClosure(row: BusinessCalendarClosureRecord) =
        BusinessCalendarClosure(
            id = checkNotNull(row.id),
            organisationId = checkNotNull(row.organisationId),
            branchId = row.branchId,
            closureDate = checkNotNull(row.closureDate),
            reason = checkNotNull(row.reason),
            status = ClosureStatus.valueOf(checkNotNull(row.status)),
            proposedBy = checkNotNull(row.proposedBy),
            proposedAt = checkNotNull(row.proposedAt).toInstant(),
            decidedBy = row.decidedBy,
            decidedAt = row.decidedAt?.toInstant(),
            decisionReason = row.decisionReason,
            cancelledBy = row.cancelledBy,
            cancelledAt = row.cancelledAt?.toInstant(),
            cancellationReason = row.cancellationReason,
        )

    private companion object {
        /** The all-zero UUID that stands for "no branch" in `branch_key` (V40's device). */
        val NO_BRANCH: UUID = UUID(0L, 0L)

        /** The statuses a pending closure may move to through [decide]. */
        val DECIDED_STATUSES: Set<ClosureStatus> =
            setOf(ClosureStatus.APPROVED, ClosureStatus.REJECTED, ClosureStatus.WITHDRAWN)
    }
}
