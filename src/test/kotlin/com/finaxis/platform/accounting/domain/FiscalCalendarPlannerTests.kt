package com.finaxis.platform.accounting.domain

import com.finaxis.platform.common.application.ApplicationException
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.Month
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The pure rules of calendar planning, appending and the derived year status (#363). */
class FiscalCalendarPlannerTests {
    private val yearStart = LocalDate.of(2027, 1, 1)
    private val yearEnd = LocalDate.of(2027, 12, 31)

    @Test
    fun `a calendar plan names its months and numbers them from one`() {
        val plan =
            FiscalCalendarPlanner.plan("FY2028", FiscalYearLayout.CalendarMonths(2027, Month.JULY))

        assertEquals("July 2027", plan.periods.first().name)
        assertEquals("June 2028", plan.periods.last().name)
        assertEquals((1..12).toList(), plan.periods.map { it.number })
        assertEquals(LocalDate.of(2027, 7, 1), plan.startDate)
        assertEquals(LocalDate.of(2028, 6, 30), plan.endDate)
    }

    @Test
    fun `a week pattern covers exactly 52 or 53 weeks from its first day`() {
        listOf(WeekPatternKind.FOUR_FOUR_FIVE, WeekPatternKind.THIRTEEN_FOUR_WEEK).forEach { kind ->
            val standard =
                FiscalCalendarPlanner.plan(
                    "FY",
                    FiscalYearLayout.WeekPattern(yearStart, kind),
                )
            val long =
                FiscalCalendarPlanner.plan(
                    "FY",
                    FiscalYearLayout.WeekPattern(yearStart, kind, true),
                )

            assertEquals(yearStart.plusDays(364 - 1), standard.endDate, "$kind")
            assertEquals(yearStart.plusDays(371 - 1), long.endDate, "$kind")
            assertEquals(kind.weeksPerPeriod.size, standard.periods.size)
        }
    }

    @Test
    fun `a year spans one to 371 days whatever its layout (COA-17)`() {
        // Every layout the planner generates stays inside the bound, so it refuses nothing that
        // was valid before: twelve calendar months from any month of a leap span (at most 366
        // days) and the 53-week year (exactly 371).
        Month.entries.forEach { month ->
            listOf(2023, 2024).forEach { year ->
                FiscalCalendarPlanner.plan("FY", FiscalYearLayout.CalendarMonths(year, month))
            }
        }
        val longest =
            FiscalCalendarPlanner.plan(
                "FY",
                FiscalYearLayout.WeekPattern(yearStart, WeekPatternKind.FOUR_FOUR_FIVE, true),
            )
        assertEquals(371, daysOf(longest.startDate, longest.endDate))
        // A one-day stub year, and an explicit year of exactly 371 days, are legitimate.
        explicit(yearStart to yearStart)
        explicit(
            yearStart to yearStart.plusDays(184),
            yearStart.plusDays(185) to yearEnd.plusDays(6),
        )

        // 372 days: each period is within its own bound (366 days, 53 periods); the sum was not.
        val refused =
            assertFailsWith<ApplicationException> {
                explicit(
                    yearStart to yearStart.plusDays(185),
                    yearStart.plusDays(186) to yearEnd.plusDays(7),
                )
            }
        assertEquals(FiscalCalendarPlanner.YEAR_TOO_LONG, refused.code)
        assertEquals(
            FiscalCalendarPlanner.YEAR_TOO_LONG,
            assertFailsWith<ApplicationException> {
                explicit(yearStart to yearEnd, yearEnd.plusDays(1) to yearEnd.plusDays(366))
            }.code,
        )
        FiscalCalendarPlanner.requireYearBounds(yearStart, yearStart.plusDays(370))
        assertEquals(
            FiscalCalendarPlanner.YEAR_TOO_LONG,
            assertFailsWith<ApplicationException> {
                FiscalCalendarPlanner.requireYearBounds(yearStart, yearStart.plusDays(371))
            }.code,
        )
        assertEquals(
            FiscalCalendarPlanner.CALENDAR_BOUNDS,
            assertFailsWith<ApplicationException> {
                FiscalCalendarPlanner.requireYearBounds(yearStart, yearStart.minusDays(1))
            }.code,
        )
    }

    private fun explicit(vararg bounds: Pair<LocalDate, LocalDate>) =
        FiscalCalendarPlanner.plan(
            "FY",
            FiscalYearLayout.Explicit(bounds.map { (start, end) -> ExplicitPeriod(start, end) }),
        )

    private fun daysOf(
        start: LocalDate,
        end: LocalDate,
    ): Long = end.toEpochDay() - start.toEpochDay() + 1

    @Test
    fun `the next slot is the year's first day, then the day after the last period`() {
        val first = FiscalYearTiling.nextSlot(yearStart, yearEnd, null, null)
        val second = FiscalYearTiling.nextSlot(yearStart, yearEnd, 1, LocalDate.of(2027, 1, 31))

        assertEquals(NextPeriodSlot(1, yearStart), first)
        assertEquals(NextPeriodSlot(2, LocalDate.of(2027, 2, 1)), second)
        assertNull(FiscalYearTiling.nextSlot(yearStart, yearEnd, 12, yearEnd), "fully divided")
    }

    @Test
    fun `an appended period must be the next one and end inside the year`() {
        val slot = NextPeriodSlot(2, LocalDate.of(2027, 2, 1))

        fun refusal(period: PlannedPeriod): String =
            assertFailsWith<ApplicationException> {
                FiscalYearTiling.requireAppendable(slot, yearEnd, period)
            }.code

        FiscalYearTiling.requireAppendable(
            slot,
            yearEnd,
            PlannedPeriod(2, "February 2027", LocalDate.of(2027, 2, 1), LocalDate.of(2027, 2, 28)),
        )
        assertEquals(
            "accounting.fiscal_period_not_contiguous",
            refusal(PlannedPeriod(3, "p", LocalDate.of(2027, 2, 1), LocalDate.of(2027, 2, 28))),
        )
        assertEquals(
            "accounting.fiscal_period_not_contiguous",
            refusal(PlannedPeriod(2, "p", LocalDate.of(2027, 2, 2), LocalDate.of(2027, 2, 28))),
        )
        assertEquals(
            "accounting.fiscal_period_outside_year",
            refusal(PlannedPeriod(2, "p", LocalDate.of(2027, 2, 1), LocalDate.of(2028, 1, 1))),
        )
        assertEquals(
            "accounting.fiscal_period_name_invalid",
            refusal(PlannedPeriod(2, " ", LocalDate.of(2027, 2, 1), LocalDate.of(2027, 2, 28))),
        )
        assertEquals(
            "accounting.fiscal_calendar_bounds_invalid",
            refusal(PlannedPeriod(2, "p", LocalDate.of(2027, 2, 1), LocalDate.of(2027, 1, 1))),
        )
    }

    @Test
    fun `no year is appended past the period count a layout may carry`() {
        val last = FiscalCalendarPlanner.MAX_PERIODS_PER_YEAR
        val start = LocalDate.of(2027, 6, 1)
        val oneDay = PlannedPeriod(last, "P$last", start, start)
        val oneDayAfter = PlannedPeriod(last + 1, "P${last + 1}", start, start)
        val wideYearEnd = LocalDate.of(2027, 12, 31)

        FiscalYearTiling.requireAppendable(NextPeriodSlot(last, start), wideYearEnd, oneDay)
        val refusal =
            assertFailsWith<ApplicationException> {
                FiscalYearTiling.requireAppendable(
                    NextPeriodSlot(last + 1, start),
                    wideYearEnd,
                    oneDayAfter,
                )
            }

        assertEquals("accounting.fiscal_calendar_period_count_invalid", refusal.code)
    }

    @Test
    fun `a year is closed only when fully divided and every period is closed or locked`() {
        fun year(vararg statuses: FiscalPeriodStatus) =
            FiscalYearStatus.derive(
                yearStart,
                yearEnd,
                statuses.mapIndexed { index, status ->
                    // Two halves: January to June and July to December.
                    val start = if (index == 0) yearStart else LocalDate.of(2027, 7, 1)
                    val end = if (index == 0) LocalDate.of(2027, 6, 30) else yearEnd
                    FiscalPeriodSnapshot(
                        FiscalPeriodKey(UUID.randomUUID(), UUID.randomUUID()),
                        start,
                        end,
                        status,
                    )
                },
            )

        assertFalse(year().closed, "no periods")
        assertFalse(year(FiscalPeriodStatus.CLOSED).closed, "half the year is undivided")
        assertFalse(year(FiscalPeriodStatus.CLOSED, FiscalPeriodStatus.OPEN).closed)
        assertFalse(year(FiscalPeriodStatus.CLOSED, FiscalPeriodStatus.FUTURE).closed)
        assertTrue(year(FiscalPeriodStatus.CLOSED, FiscalPeriodStatus.CLOSED).closed)
        assertTrue(year(FiscalPeriodStatus.CLOSED, FiscalPeriodStatus.LOCKED).closed)
        assertFalse(year(FiscalPeriodStatus.CLOSED, FiscalPeriodStatus.LOCKED).locked)
        assertTrue(year(FiscalPeriodStatus.LOCKED, FiscalPeriodStatus.LOCKED).locked)
    }
}
