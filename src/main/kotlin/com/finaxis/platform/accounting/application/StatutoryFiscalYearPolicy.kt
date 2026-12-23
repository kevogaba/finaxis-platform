package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.FiscalYearLayout
import com.finaxis.platform.common.application.InvalidOperationException
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.time.MonthDay
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * Holds a new fiscal year to the statutory start of the tenant's regulatory pack (ADR 0061 D9, A3).
 *
 * A year ends on the day before the statutory start and begins on it. It may be shorter only as
 * the tenant's first year, or as the one transition year that starts the day after a year ending
 * on another day; it is never longer. No year may be created before a later short year, because
 * every accepted year ends on the statutory end and so none could fill the gap between them. A
 * 4-4-5 or 13 by 4 week layout is refused by its kind, because its year end moves. The pack is read
 * on the later of the year's first day and the business date, since a published value can never
 * apply to a past date (ADR 0061 A9). Existing years are not judged.
 */
@Component
class StatutoryFiscalYearPolicy(
    private val statutory: StatutoryFiscalYear,
    private val history: FiscalYearHistory,
    private val businessDates: AccountingBusinessDateLookup,
) {
    /** Refuses a new year the tenant's pack does not allow; [layout] is null for bare bounds. */
    fun requireStatutory(
        organisationId: UUID,
        startDate: LocalDate,
        endDate: LocalDate,
        layout: FiscalYearLayout?,
    ) {
        val today = businessDates.currentBusinessDate(organisationId)?.businessDate
        val asOf = maxOf(startDate, today ?: startDate)
        val start = statutory.startFor(organisationId, asOf) ?: return
        val nextStart = endDate.plusDays(1)
        val statutoryStart = nextStart.minusYears(1)
        val endsOnTheStatutoryEnd =
            layout !is FiscalYearLayout.WeekPattern && MonthDay.from(nextStart) == start
        val lengthAllowed =
            startDate == statutoryStart ||
                (
                    startDate > statutoryStart &&
                        followsOnFromAnyEarlierYear(organisationId, startDate)
                )
        val allowed =
            endsOnTheStatutoryEnd &&
                lengthAllowed &&
                !strandsALaterShortYear(organisationId, endDate, start)
        if (!allowed) throw refusal(start)
    }

    /**
     * True for the first year, and for a year starting the day after the latest earlier one. A
     * shorter year that follows on cannot follow a year that ended on the statutory end: it would
     * then start on the statutory start and be a full year.
     */
    private fun followsOnFromAnyEarlierYear(
        organisationId: UUID,
        startDate: LocalDate,
    ): Boolean {
        val previousEnd = history.latestYearEndBefore(organisationId, startDate)
        return previousEnd == null || previousEnd.plusDays(1) == startDate
    }

    /**
     * True when the next year after [endDate] is shorter than a full year and starts off the
     * statutory start: full years from [endDate] never reach its first day, and a shorter year in
     * between would have to end on the statutory end too.
     */
    private fun strandsALaterShortYear(
        organisationId: UUID,
        endDate: LocalDate,
        start: MonthDay,
    ): Boolean {
        val later = history.earliestYearStartingAfter(organisationId, endDate) ?: return false
        val short = later.startDate > later.endDate.plusDays(1).minusYears(1)
        return short && MonthDay.from(later.startDate) != start
    }

    private fun refusal(start: MonthDay) =
        InvalidOperationException(
            code = PostingErrorCodes.FISCAL_YEAR_NOT_STATUTORY,
            safeDetail =
                "The organisation's regulatory pack requires a fiscal year that starts on day " +
                    DAY_MONTH.format(start) +
                    " and ends the day before; only a first or transition year may be shorter, " +
                    "and no gap may be left that a later shorter year makes unfillable.",
        )

    private companion object {
        val DAY_MONTH: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM")
    }
}
