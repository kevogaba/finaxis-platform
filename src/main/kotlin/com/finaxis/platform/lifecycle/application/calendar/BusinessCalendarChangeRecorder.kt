package com.finaxis.platform.lifecycle.application.calendar

import com.finaxis.platform.common.audit.ColumnChange
import com.finaxis.platform.common.audit.ConfigurationChange
import com.finaxis.platform.common.audit.ConfigurationChangeRecorder
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.lifecycle.domain.ClosureStatus
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Records the business calendar's configuration changes in the change log (#504, ADR 0060 D9,
 * W4; decision L). A holiday is recorded under the `PLATFORM` organisation (Q4), and its values
 * are kept: the market, the date, the name, the citation and the status. A reason is never
 * recorded, nor an actor or audit column.
 *
 * Every call joins the caller's transaction through [ConfigurationChangeRecorder], so a row
 * commits or rolls back with the act it describes.
 */
@Component
class BusinessCalendarChangeRecorder(
    private val recorder: ConfigurationChangeRecorder,
) {
    /** Records a new holiday: each of its recorded columns is an addition. */
    fun holidayCreated(
        actorId: UUID,
        holiday: MarketHoliday,
    ) {
        recordHoliday(
            actorId = actorId,
            holiday = holiday,
            columns =
                holidaySnapshot(holiday).map { (column, value) ->
                    ColumnChange.added(column, value)
                },
        )
    }

    /** Records the columns that [before] and [after] differ on, each as a modification. */
    fun holidayChanged(
        actorId: UUID,
        before: MarketHoliday,
        after: MarketHoliday,
    ) {
        val columns =
            holidaySnapshot(before).zip(holidaySnapshot(after)).mapNotNull { (old, new) ->
                ColumnChange.diff(old.first, old.second, new.second)
            }
        recordHoliday(actorId = actorId, holiday = after, columns = columns)
    }

    /**
     * Records a new closure proposal: its branch (only for a branch closure), its date and its
     * status, each as an addition. The reason is never recorded (decision L).
     */
    fun closureProposed(
        actorId: UUID,
        closure: BusinessCalendarClosure,
    ) {
        val columns =
            listOfNotNull(
                closure.branchId?.let { ColumnChange.added(CLOSURE_BRANCH_COLUMN, it) },
                ColumnChange.added(CLOSURE_DATE_COLUMN, closure.closureDate),
                ColumnChange.added(STATUS_COLUMN, closure.status),
            )
        recordClosure(actorId = actorId, closure = closure, columns = columns, approvedBy = null)
    }

    /**
     * Records a closure's status moving from [from] to its status in [closure]. [approvedBy] is
     * the approving actor on an approval and null on every other act.
     */
    fun closureStatusChanged(
        actorId: UUID,
        from: ClosureStatus,
        closure: BusinessCalendarClosure,
        approvedBy: UUID?,
    ) {
        recordClosure(
            actorId = actorId,
            closure = closure,
            columns = listOf(ColumnChange.modified(STATUS_COLUMN, from, closure.status)),
            approvedBy = approvedBy,
        )
    }

    private fun recordClosure(
        actorId: UUID,
        closure: BusinessCalendarClosure,
        columns: List<ColumnChange>,
        approvedBy: UUID?,
    ) {
        recorder.record(
            ConfigurationChange(
                organisationId = closure.organisationId,
                actorId = actorId,
                module = CONFIGURATION_MODULE,
                entityType = CLOSURE_ENTITY,
                entityId = closure.id,
                tableAffected = CLOSURE_TABLE,
                columns = columns,
                approvedBy = approvedBy,
                branchId = closure.branchId,
            ),
        )
    }

    private fun recordHoliday(
        actorId: UUID,
        holiday: MarketHoliday,
        columns: List<ColumnChange>,
    ) {
        recorder.record(
            ConfigurationChange(
                organisationId = PlatformOrganisation.ID,
                actorId = actorId,
                module = CONFIGURATION_MODULE,
                entityType = HOLIDAY_ENTITY,
                entityId = holiday.id,
                tableAffected = HOLIDAY_TABLE,
                columns = columns,
            ),
        )
    }

    /** The recorded columns of [holiday], in their physical names, in a fixed order. */
    private fun holidaySnapshot(holiday: MarketHoliday): List<Pair<String, Any?>> =
        listOf(
            "market_code" to holiday.marketCode,
            "holiday_date" to holiday.holidayDate,
            "name" to holiday.name,
            "source_citation" to holiday.sourceCitation,
            "status" to holiday.status,
        )

    private companion object {
        const val CONFIGURATION_MODULE = "lifecycle"
        const val HOLIDAY_ENTITY = "MARKET_PUBLIC_HOLIDAY"
        const val HOLIDAY_TABLE = "market_public_holiday"
        const val CLOSURE_ENTITY = "BUSINESS_CALENDAR_CLOSURE"
        const val CLOSURE_TABLE = "business_calendar_closure"
        const val CLOSURE_BRANCH_COLUMN = "branch_id"
        const val CLOSURE_DATE_COLUMN = "closure_date"
        const val STATUS_COLUMN = "status"
    }
}
