package com.finaxis.platform.lifecycle.schema

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.BUSINESS_CALENDAR_CLOSURE
import com.finaxis.platform.jooq.tables.references.MARKET_PUBLIC_HOLIDAY
import org.jooq.DSLContext
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * The row builders the business-calendar schema classes share (#507, `V62`). Every write goes
 * through the application role's connection, the one production runs as, so a subclass's
 * refusals and privilege assertions exercise it. The builders take the defaults of a valid row
 * and let a test change one field to fire one constraint.
 */
open class BusinessCalendarRowsSupport(
    protected val dsl: DSLContext,
) {
    protected val sequence = AtomicInteger()

    protected fun headOffice(organisation: UUID): UUID =
        dsl
            .select(BRANCH.ID)
            .from(BRANCH)
            .where(BRANCH.ORGANISATION_ID.eq(organisation))
            .fetchSingle(BRANCH.ID)!!

    /** Inserts one holiday through the application role; the id is the column default. */
    protected fun insertHoliday(
        market: String = "GH",
        date: LocalDate,
        shape: HolidayShape.() -> Unit = {},
    ): UUID {
        val h = HolidayShape().apply(shape)
        return dsl
            .insertInto(MARKET_PUBLIC_HOLIDAY)
            .set(MARKET_PUBLIC_HOLIDAY.MARKET_CODE, market)
            .set(MARKET_PUBLIC_HOLIDAY.HOLIDAY_DATE, date)
            .set(MARKET_PUBLIC_HOLIDAY.NAME, h.name)
            .set(MARKET_PUBLIC_HOLIDAY.SOURCE_CITATION, h.citation)
            .set(MARKET_PUBLIC_HOLIDAY.STATUS, h.status)
            .set(MARKET_PUBLIC_HOLIDAY.CREATED_AT, now())
            .set(MARKET_PUBLIC_HOLIDAY.UPDATED_AT, now())
            .set(MARKET_PUBLIC_HOLIDAY.ROW_VERSION, h.rowVersion)
            .returning(MARKET_PUBLIC_HOLIDAY.ID)
            .fetchOne()
            ?.id ?: error("the holiday insert returned no id")
    }

    /** The columns of one holiday a test may change; the defaults are a valid ACTIVE holiday. */
    protected class HolidayShape {
        var name = "Test holiday"
        var citation = "Gazette notice 1"
        var status = "ACTIVE"
        var rowVersion = 0L
    }

    /**
     * The decision and cancellation columns of one closure. A decision or a cancellation stamps
     * its time when its actor is given, unless the test sets the time itself, so a shape test can
     * leave one half of a pair out.
     */
    protected class Acts(
        val decidedBy: UUID? = null,
        val decidedAt: OffsetDateTime? = null,
        val decisionReason: String? = null,
        val cancelledBy: UUID? = null,
        val cancelledAt: OffsetDateTime? = null,
        val cancellationReason: String? = null,
    )

    /**
     * One closure as the application role writes it. The defaults are a valid PENDING closure of
     * the tenant on a date no other row of this class uses; a test changes one field to fire one
     * constraint.
     */
    protected class ClosureRow(
        val organisation: UUID,
        val branch: UUID? = null,
        val date: LocalDate? = null,
        val status: String = "PENDING",
        val proposedBy: UUID = uuidV7(),
        val acts: Acts = Acts(),
    ) {
        var reason = "Closed for the test"
        var rowVersion = 0L
    }

    /** Inserts one closure through the application role; the id is the column default. */
    protected fun insertClosure(row: ClosureRow): UUID =
        dsl
            .insertInto(BUSINESS_CALENDAR_CLOSURE)
            .set(BUSINESS_CALENDAR_CLOSURE.ORGANISATION_ID, row.organisation)
            .set(BUSINESS_CALENDAR_CLOSURE.BRANCH_ID, row.branch)
            .set(BUSINESS_CALENDAR_CLOSURE.CLOSURE_DATE, row.date ?: nextDate())
            .set(BUSINESS_CALENDAR_CLOSURE.REASON, row.reason)
            .set(BUSINESS_CALENDAR_CLOSURE.STATUS, row.status)
            .set(BUSINESS_CALENDAR_CLOSURE.PROPOSED_BY, row.proposedBy)
            .set(BUSINESS_CALENDAR_CLOSURE.PROPOSED_AT, now())
            .set(BUSINESS_CALENDAR_CLOSURE.DECIDED_BY, row.acts.decidedBy)
            .set(
                BUSINESS_CALENDAR_CLOSURE.DECIDED_AT,
                row.acts.decidedAt ?: stamp(row.acts.decidedBy),
            ).set(BUSINESS_CALENDAR_CLOSURE.DECISION_REASON, row.acts.decisionReason)
            .set(BUSINESS_CALENDAR_CLOSURE.CANCELLED_BY, row.acts.cancelledBy)
            .set(
                BUSINESS_CALENDAR_CLOSURE.CANCELLED_AT,
                row.acts.cancelledAt ?: stamp(row.acts.cancelledBy),
            ).set(BUSINESS_CALENDAR_CLOSURE.CANCELLATION_REASON, row.acts.cancellationReason)
            .set(BUSINESS_CALENDAR_CLOSURE.CREATED_AT, now())
            .set(BUSINESS_CALENDAR_CLOSURE.UPDATED_AT, now())
            .set(BUSINESS_CALENDAR_CLOSURE.ROW_VERSION, row.rowVersion)
            .returning(BUSINESS_CALENDAR_CLOSURE.ID)
            .fetchOne()
            ?.id ?: error("the closure insert returned no id")

    protected fun approvedRow(
        organisation: UUID,
        day: LocalDate,
    ): ClosureRow =
        ClosureRow(
            organisation,
            date = day,
            status = "APPROVED",
            acts = Acts(decidedBy = uuidV7()),
        )

    protected fun rejectedRow(
        organisation: UUID,
        decisionReason: String?,
    ): ClosureRow =
        ClosureRow(
            organisation,
            status = "REJECTED",
            acts = Acts(decidedBy = uuidV7(), decisionReason = decisionReason),
        )

    protected fun cancelledRow(
        organisation: UUID,
        cancellationReason: String,
    ): ClosureRow {
        val approver = uuidV7()
        return ClosureRow(
            organisation,
            status = "CANCELLED",
            acts =
                Acts(
                    decidedBy = approver,
                    cancelledBy = approver,
                    cancellationReason = cancellationReason,
                ),
        )
    }

    /** Reads a closure's branch key, the generated column, through the application role. */
    protected fun keyOf(closure: UUID): UUID? =
        dsl
            .select(BUSINESS_CALENDAR_CLOSURE.BRANCH_KEY)
            .from(BUSINESS_CALENDAR_CLOSURE)
            .where(BUSINESS_CALENDAR_CLOSURE.ID.eq(closure))
            .fetchSingle(BUSINESS_CALENDAR_CLOSURE.BRANCH_KEY)

    /** Reads a closure's status under `SELECT ... FOR UPDATE`, the row lock the service takes. */
    protected fun lockedStatus(closure: UUID): String? =
        dsl
            .selectFrom(BUSINESS_CALENDAR_CLOSURE)
            .where(BUSINESS_CALENDAR_CLOSURE.ID.eq(closure))
            .forUpdate()
            .fetchOne()
            ?.status

    protected fun nameOf(holiday: UUID): String? =
        dsl
            .select(MARKET_PUBLIC_HOLIDAY.NAME)
            .from(MARKET_PUBLIC_HOLIDAY)
            .where(MARKET_PUBLIC_HOLIDAY.ID.eq(holiday))
            .fetchSingle(MARKET_PUBLIC_HOLIDAY.NAME)

    protected fun statusOf(closure: UUID): String? =
        dsl
            .select(BUSINESS_CALENDAR_CLOSURE.STATUS)
            .from(BUSINESS_CALENDAR_CLOSURE)
            .where(BUSINESS_CALENDAR_CLOSURE.ID.eq(closure))
            .fetchSingle(BUSINESS_CALENDAR_CLOSURE.STATUS)

    /** A date no earlier row of this class uses, so a closure never collides by accident. */
    protected fun nextDate(): LocalDate = CLOSURE_DAY.plusDays(sequence.incrementAndGet().toLong())

    /** A market `GH` day in 2095 that no earlier holiday of this class uses. */
    protected fun nextHolidayDay(): LocalDate =
        HOLIDAY_DAY.plusDays(holidaySequence.incrementAndGet().toLong())

    protected fun stamp(actor: UUID?): OffsetDateTime? = actor?.let { now() }

    protected fun now(): OffsetDateTime = OffsetDateTime.now()

    protected companion object {
        /** Holidays are one global table, so their days come from one counter per JVM. */
        val holidaySequence = AtomicInteger()

        /** Market `GH` in 2095 is this class's alone; no other test writes a holiday there. */
        val HOLIDAY_DAY: LocalDate = LocalDate.of(2095, 12, 25)

        /** Closure dates start in 2095, well clear of the other classes' years. */
        val CLOSURE_DAY: LocalDate = LocalDate.of(2095, 1, 1)

        val NIL: UUID = UUID(0L, 0L)
    }
}
