package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.jooq.tables.records.CheckoffCycleRecord
import com.finaxis.platform.jooq.tables.records.CheckoffScheduleLineRecord
import com.finaxis.platform.jooq.tables.references.CHECKOFF_CYCLE
import com.finaxis.platform.jooq.tables.references.CHECKOFF_SCHEDULE_LINE
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.checkoff.BuiltCheckoffSchedule
import com.finaxis.platform.payments.application.checkoff.CheckoffCycle
import com.finaxis.platform.payments.application.checkoff.CheckoffFilter
import com.finaxis.platform.payments.application.checkoff.CheckoffRequest
import com.finaxis.platform.payments.application.checkoff.CheckoffSchedule
import com.finaxis.platform.payments.application.checkoff.CheckoffStore
import com.finaxis.platform.payments.application.checkoff.NewCheckoffCycle
import com.finaxis.platform.payments.domain.CheckoffCycleStatus
import com.finaxis.platform.payments.domain.CheckoffDigest
import com.finaxis.platform.payments.domain.CheckoffExclusion
import com.finaxis.platform.payments.domain.CheckoffExpectation
import com.finaxis.platform.payments.domain.CheckoffFailure
import com.finaxis.platform.payments.domain.CheckoffLine
import org.jooq.DSLContext
import org.jooq.UpdateSetMoreStep
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.HexFormat
import java.util.UUID

/** `checkoff_cycle` and `checkoff_schedule_line` (`V118`); tenant-scoped throughout. */
@Component
class JooqCheckoffStore(
    private val dsl: DSLContext,
) : CheckoffStore {
    override fun insert(
        organisationId: UUID,
        cycle: NewCheckoffCycle,
        actorId: UUID,
    ): CheckoffCycle {
        val now = DSL.currentOffsetDateTime()
        val id =
            dsl
                .insertInto(CHECKOFF_CYCLE)
                .set(CHECKOFF_CYCLE.ORGANISATION_ID, organisationId)
                .set(CHECKOFF_CYCLE.EMPLOYER_ID, cycle.employerId)
                .set(CHECKOFF_CYCLE.PERIOD, cycle.period)
                .set(CHECKOFF_CYCLE.CURRENCY_CODE, cycle.currencyCode)
                .set(CHECKOFF_CYCLE.STATUS, CheckoffCycleStatus.OPEN.name)
                .set(CHECKOFF_CYCLE.CREATED_AT, now)
                .set(CHECKOFF_CYCLE.CREATED_BY, actorId)
                .set(CHECKOFF_CYCLE.UPDATED_AT, now)
                .set(CHECKOFF_CYCLE.UPDATED_BY, actorId)
                .returning(CHECKOFF_CYCLE.ID)
                .fetchSingle()
                .id
        return checkNotNull(find(organisationId, checkNotNull(id)))
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): CheckoffCycle? {
        val query =
            dsl
                .selectFrom(CHECKOFF_CYCLE)
                .where(CHECKOFF_CYCLE.ORGANISATION_ID.eq(organisationId))
                .and(CHECKOFF_CYCLE.ID.eq(id))
        return (if (forUpdate) query.forUpdate().fetchOne() else query.fetchOne())?.toCycle()
    }

    override fun list(
        organisationId: UUID,
        filter: CheckoffFilter,
        page: Int,
        size: Int,
    ): PaymentPage<CheckoffCycle> {
        var condition = CHECKOFF_CYCLE.ORGANISATION_ID.eq(organisationId)
        filter.employerId?.let { condition = condition.and(CHECKOFF_CYCLE.EMPLOYER_ID.eq(it)) }
        filter.status?.let { condition = condition.and(CHECKOFF_CYCLE.STATUS.eq(it.name)) }
        return PaymentPage(
            items =
                dsl
                    .selectFrom(CHECKOFF_CYCLE)
                    .where(condition)
                    .orderBy(CHECKOFF_CYCLE.PERIOD.desc(), CHECKOFF_CYCLE.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toCycle() },
            totalItems = dsl.fetchCount(CHECKOFF_CYCLE, condition).toLong(),
        )
    }

    override fun markBuilding(
        cycle: CheckoffCycle,
        fileProfileId: UUID,
        asOf: LocalDate,
        actorId: UUID,
    ): CheckoffCycle =
        dsl
            .update(CHECKOFF_CYCLE)
            .set(CHECKOFF_CYCLE.STATUS, CheckoffCycleStatus.BUILDING.name)
            .set(CHECKOFF_CYCLE.SCHEDULE_RUN, CHECKOFF_CYCLE.SCHEDULE_RUN.plus(1))
            .set(CHECKOFF_CYCLE.SCHEDULE_PROFILE_ID, fileProfileId)
            .set(CHECKOFF_CYCLE.SCHEDULE_AS_OF, asOf)
            .set(CHECKOFF_CYCLE.SCHEDULE_REQUESTED_BY, actorId)
            .setNull(CHECKOFF_CYCLE.SCHEDULE_FAILURE_CODE)
            .setNull(CHECKOFF_CYCLE.SCHEDULE_OBJECT_ID)
            .setNull(CHECKOFF_CYCLE.SCHEDULE_DIGEST)
            .setNull(CHECKOFF_CYCLE.LINE_COUNT)
            .setNull(CHECKOFF_CYCLE.EXCLUDED_COUNT)
            .setNull(CHECKOFF_CYCLE.EXPECTED_AMOUNT)
            .setNull(CHECKOFF_CYCLE.SCHEDULED_AT)
            .set(CHECKOFF_CYCLE.UPDATED_BY, actorId)
            .write(cycle)

    override fun markScheduled(
        cycle: CheckoffCycle,
        built: BuiltCheckoffSchedule,
    ): CheckoffCycle {
        val (excluded, asked) = built.lines.partition { it.expectation == null }
        insertLines(cycle, checkNotNull(cycle.request), built.lines)
        return dsl
            .update(CHECKOFF_CYCLE)
            .set(CHECKOFF_CYCLE.STATUS, CheckoffCycleStatus.SCHEDULED.name)
            .set(CHECKOFF_CYCLE.SCHEDULE_OBJECT_ID, built.storedObjectId)
            .set(CHECKOFF_CYCLE.SCHEDULE_DIGEST, CheckoffDigest.of(built.lines))
            .set(CHECKOFF_CYCLE.LINE_COUNT, asked.distinctBy { it.memberId }.size)
            .set(CHECKOFF_CYCLE.EXCLUDED_COUNT, excluded.size)
            .set(
                CHECKOFF_CYCLE.EXPECTED_AMOUNT,
                asked.sumOf { checkNotNull(it.expectation).amount },
            ).set(CHECKOFF_CYCLE.SCHEDULED_AT, DSL.currentOffsetDateTime())
            .write(cycle)
    }

    override fun markFailed(
        cycle: CheckoffCycle,
        failure: CheckoffFailure,
        excluded: List<CheckoffLine>,
    ): CheckoffCycle {
        insertLines(cycle, checkNotNull(cycle.request), excluded)
        return dsl
            .update(CHECKOFF_CYCLE)
            .set(CHECKOFF_CYCLE.STATUS, CheckoffCycleStatus.OPEN.name)
            .set(CHECKOFF_CYCLE.SCHEDULE_FAILURE_CODE, failure.name)
            .write(cycle)
    }

    override fun mark(
        cycle: CheckoffCycle,
        to: CheckoffCycleStatus,
        actorId: UUID,
    ): CheckoffCycle {
        val marked =
            dsl
                .update(CHECKOFF_CYCLE)
                .set(CHECKOFF_CYCLE.STATUS, to.name)
                .set(CHECKOFF_CYCLE.UPDATED_BY, actorId)
        val closed = CHECKOFF_CYCLE.CLOSED_AT
        return if (to == CheckoffCycleStatus.CLOSED) {
            marked.set(closed, DSL.currentOffsetDateTime()).write(cycle)
        } else {
            marked.write(cycle)
        }
    }

    override fun lines(
        cycle: CheckoffCycle,
        excluded: Boolean?,
        page: Int,
        size: Int,
    ): PaymentPage<CheckoffLine> {
        // A run that is not built has no line, and one that failed only those left out.
        var condition =
            CHECKOFF_SCHEDULE_LINE.ORGANISATION_ID
                .eq(cycle.organisationId)
                .and(CHECKOFF_SCHEDULE_LINE.CHECKOFF_CYCLE_ID.eq(cycle.id))
                .and(CHECKOFF_SCHEDULE_LINE.SCHEDULE_RUN.eq(cycle.request?.run ?: 0))
        excluded?.let {
            val reason = CHECKOFF_SCHEDULE_LINE.EXCLUDED_REASON
            condition = condition.and(if (it) reason.isNotNull else reason.isNull)
        }
        return PaymentPage(
            items =
                dsl
                    .selectFrom(CHECKOFF_SCHEDULE_LINE)
                    .where(condition)
                    .orderBy(
                        CHECKOFF_SCHEDULE_LINE.MEMBER_ID,
                        CHECKOFF_SCHEDULE_LINE.OBLIGATION_TYPE,
                        CHECKOFF_SCHEDULE_LINE.OBLIGATION_REFERENCE,
                    ).limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toLine() },
            totalItems = dsl.fetchCount(CHECKOFF_SCHEDULE_LINE, condition).toLong(),
        )
    }

    private fun insertLines(
        cycle: CheckoffCycle,
        request: CheckoffRequest,
        lines: List<CheckoffLine>,
    ) = lines.chunked(BATCH).forEach { chunk ->
        dsl
            .insertInto(
                CHECKOFF_SCHEDULE_LINE,
                CHECKOFF_SCHEDULE_LINE.ORGANISATION_ID,
                CHECKOFF_SCHEDULE_LINE.CHECKOFF_CYCLE_ID,
                CHECKOFF_SCHEDULE_LINE.SCHEDULE_RUN,
                CHECKOFF_SCHEDULE_LINE.MEMBER_ID,
                CHECKOFF_SCHEDULE_LINE.OBLIGATION_TYPE,
                CHECKOFF_SCHEDULE_LINE.OBLIGATION_REFERENCE,
                CHECKOFF_SCHEDULE_LINE.EXPECTED_AMOUNT,
                CHECKOFF_SCHEDULE_LINE.OVERDUE_AMOUNT,
                CHECKOFF_SCHEDULE_LINE.EXCLUDED_REASON,
                CHECKOFF_SCHEDULE_LINE.CREATED_AT,
                CHECKOFF_SCHEDULE_LINE.CREATED_BY,
            ).valuesOfRows(
                chunk.map { line ->
                    val expected = line.expectation
                    DSL.row(
                        DSL.value(cycle.organisationId),
                        DSL.value(cycle.id),
                        DSL.value(request.run),
                        DSL.value(line.memberId),
                        DSL.value(expected?.type?.name, CHECKOFF_SCHEDULE_LINE.OBLIGATION_TYPE),
                        DSL.value(expected?.reference, CHECKOFF_SCHEDULE_LINE.OBLIGATION_REFERENCE),
                        DSL.value(expected?.amount ?: BigDecimal.ZERO),
                        DSL.value(expected?.overdue ?: BigDecimal.ZERO),
                        DSL.value(line.exclusion?.name, CHECKOFF_SCHEDULE_LINE.EXCLUDED_REASON),
                        DSL.currentOffsetDateTime(),
                        DSL.value(request.requestedBy),
                    )
                },
            ).execute()
    }

    /** Stamps and runs an update of the locked [cycle], and returns the row. */
    private fun UpdateSetMoreStep<CheckoffCycleRecord>.write(cycle: CheckoffCycle): CheckoffCycle {
        val rows =
            set(CHECKOFF_CYCLE.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(CHECKOFF_CYCLE.ROW_VERSION, CHECKOFF_CYCLE.ROW_VERSION.plus(1))
                .where(CHECKOFF_CYCLE.ORGANISATION_ID.eq(cycle.organisationId))
                .and(CHECKOFF_CYCLE.ID.eq(cycle.id))
                .and(CHECKOFF_CYCLE.ROW_VERSION.eq(cycle.rowVersion))
                .execute()
        check(rows == 1) { "The locked check-off cycle was not written." }
        return checkNotNull(find(cycle.organisationId, cycle.id))
    }

    private companion object {
        const val BATCH = 500
    }
}

/** The stored cycle. */
internal fun CheckoffCycleRecord.toCycle() =
    CheckoffCycle(
        id = checkNotNull(id),
        organisationId = checkNotNull(organisationId),
        employerId = checkNotNull(employerId),
        period = checkNotNull(period),
        currencyCode = checkNotNull(currencyCode),
        status = CheckoffCycleStatus.valueOf(checkNotNull(status)),
        request =
            scheduleProfileId?.let { profile ->
                CheckoffRequest(
                    run = checkNotNull(scheduleRun),
                    fileProfileId = profile,
                    asOf = checkNotNull(scheduleAsOf),
                    requestedBy = checkNotNull(scheduleRequestedBy),
                    failure = scheduleFailureCode?.let(CheckoffFailure::valueOf),
                )
            },
        schedule =
            scheduleObjectId?.let { file ->
                CheckoffSchedule(
                    storedObjectId = file,
                    digest = HexFormat.of().formatHex(checkNotNull(scheduleDigest)),
                    lineCount = checkNotNull(lineCount),
                    excludedCount = checkNotNull(excludedCount),
                    expectedAmount = checkNotNull(expectedAmount),
                    scheduledAt = checkNotNull(scheduledAt).toInstant(),
                )
            },
        openedBy = createdBy,
        openedAt = checkNotNull(createdAt).toInstant(),
        closedAt = closedAt?.toInstant(),
        rowVersion = checkNotNull(rowVersion),
    )

/** One line of a schedule. */
internal fun CheckoffScheduleLineRecord.toLine() =
    CheckoffLine(
        memberId = checkNotNull(memberId),
        expectation =
            obligationType?.let {
                CheckoffExpectation(
                    type = ObligationType.valueOf(it),
                    reference = checkNotNull(obligationReference),
                    amount = checkNotNull(expectedAmount),
                    overdue = checkNotNull(overdueAmount),
                )
            },
        exclusion = excludedReason?.let(CheckoffExclusion::valueOf),
    )
