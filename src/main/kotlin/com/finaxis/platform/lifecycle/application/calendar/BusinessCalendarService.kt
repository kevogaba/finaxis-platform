package com.finaxis.platform.lifecycle.application.calendar

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.lifecycle.BusinessCalendar
import com.finaxis.platform.lifecycle.domain.BusinessDayRule
import com.finaxis.platform.lifecycle.domain.CalendarDateBounds
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * The [BusinessCalendar] implementation (#507, ADR 0060 D13). Each answer reads the profile once,
 * then the market's ACTIVE holidays and the tenant's APPROVED closures over the window the answer
 * needs, and hands the closed dates to [BusinessDayRule], which holds the arithmetic.
 *
 * A branch closure counts only for its own branch: [ApprovedClosureReader.approvedDates] reads the
 * tenant-wide closures plus the given branch's, and none of another branch's, so a `null` branch
 * sees tenant-wide closures only.
 */
@Service
class BusinessCalendarService(
    private val profiles: CalendarProfileSource,
    private val holidays: MarketHolidayStore,
    private val closures: ApprovedClosureReader,
) : BusinessCalendar {
    @Transactional(readOnly = true)
    override fun isBusinessDay(
        organisationId: UUID,
        branchId: UUID?,
        date: LocalDate,
    ): Boolean {
        requireWithinYears(date)
        val profile = profiles.profileOf(organisationId, branchId)
        val closed = closedDates(profile, organisationId, branchId, date..date)
        return BusinessDayRule.isBusinessDay(date, profile.weekendDays, closed)
    }

    @Transactional(readOnly = true)
    override fun nextBusinessDay(
        organisationId: UUID,
        branchId: UUID?,
        date: LocalDate,
    ): LocalDate {
        requireWithinYears(date)
        val window = BusinessDayRule.forwardWindow(date)
        requireWindowWithinYears(window)
        val profile = profiles.profileOf(organisationId, branchId)
        val closed = closedDates(profile, organisationId, branchId, window)
        return BusinessDayRule.next(date, profile.weekendDays, closed) ?: throw noBusinessDay()
    }

    @Transactional(readOnly = true)
    override fun previousBusinessDay(
        organisationId: UUID,
        branchId: UUID?,
        date: LocalDate,
    ): LocalDate {
        requireWithinYears(date)
        val window = BusinessDayRule.backwardWindow(date)
        requireWindowWithinYears(window)
        val profile = profiles.profileOf(organisationId, branchId)
        val closed = closedDates(profile, organisationId, branchId, window)
        return BusinessDayRule.previous(date, profile.weekendDays, closed) ?: throw noBusinessDay()
    }

    /** The holidays of the market and the approved closures of the scope inside [window]. */
    private fun closedDates(
        profile: CalendarProfile,
        organisationId: UUID,
        branchId: UUID?,
        window: ClosedRange<LocalDate>,
    ): Set<LocalDate> =
        holidays.activeDates(profile.marketCode, window) +
            closures.approvedDates(organisationId, branchId, window)

    /** Refuses a date outside years 1 to 9999: a programming error, naming no date. */
    private fun requireWithinYears(date: LocalDate) {
        require(CalendarDateBounds.isWithin(date)) { OUTSIDE_YEARS_MESSAGE }
    }

    /** Refuses a search window that would leave years 1 to 9999, so no search reads past them. */
    private fun requireWindowWithinYears(window: ClosedRange<LocalDate>) {
        require(
            CalendarDateBounds.isWithin(window.start) &&
                CalendarDateBounds.isWithin(window.endInclusive),
        ) { OUTSIDE_YEARS_MESSAGE }
    }

    /** The refusal of a search that found no business day; it names no date. */
    private fun noBusinessDay() =
        ConflictException(
            code = BusinessCalendarErrors.NO_BUSINESS_DAY,
            safeDetail = "No business day within 370 days of the given date.",
        )

    private companion object {
        /** Fixed text: a refused date is never echoed. */
        const val OUTSIDE_YEARS_MESSAGE: String =
            "A business-calendar date and its search window must fall in years 1 to 9999."
    }
}
