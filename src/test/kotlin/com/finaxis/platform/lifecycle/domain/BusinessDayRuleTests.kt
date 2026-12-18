package com.finaxis.platform.lifecycle.domain

import com.finaxis.platform.lifecycle.domain.BusinessDayRule.SEARCH_HORIZON_DAYS
import org.junit.jupiter.api.Test
import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The pure business-day arithmetic the business calendar answers with (ADR 0060 D13, #507). */
class BusinessDayRuleTests {
    private val satSun = BusinessCalendarDefaults.WEEKEND_DAYS

    /** Kenya's closed dates around the 2027 year end: a Christmas run and New Year. */
    private val kenyaYearEnd: Set<LocalDate> =
        setOf("2027-12-24", "2027-12-27", "2027-12-28", "2027-12-31", "2028-01-03")
            .map { LocalDate.parse(it) }
            .toSet()

    private fun d(value: String): LocalDate = LocalDate.parse(value)

    @Test
    fun `weekend days and closed dates are not business days`() {
        assertFalse(BusinessDayRule.isBusinessDay(d("2027-12-25"), satSun, emptySet()))
        assertFalse(BusinessDayRule.isBusinessDay(d("2027-12-27"), satSun, kenyaYearEnd))
        assertTrue(BusinessDayRule.isBusinessDay(d("2027-12-29"), satSun, kenyaYearEnd))
        assertTrue(BusinessDayRule.isBusinessDay(d("2027-12-25"), emptySet(), emptySet()))
    }

    @Test
    fun `next skips a run of consecutive holidays and a weekend`() {
        assertEquals(d("2027-12-29"), BusinessDayRule.next(d("2027-12-23"), satSun, kenyaYearEnd))
    }

    @Test
    fun `previous skips a run of consecutive holidays and a weekend`() {
        assertEquals(
            d("2027-12-23"),
            BusinessDayRule.previous(d("2027-12-29"), satSun, kenyaYearEnd),
        )
    }

    @Test
    fun `next and previous cross the year end`() {
        assertEquals(d("2028-01-04"), BusinessDayRule.next(d("2027-12-30"), satSun, kenyaYearEnd))
        assertEquals(
            d("2027-12-30"),
            BusinessDayRule.previous(d("2028-01-04"), satSun, kenyaYearEnd),
        )
    }

    @Test
    fun `a Friday holiday then a weekend and a Monday holiday is skipped in both directions`() {
        // Friday 31-12-2027 is closed; Sat, Sun and Monday 03-01-2028 are not business days.
        assertEquals(d("2028-01-04"), BusinessDayRule.next(d("2027-12-31"), satSun, kenyaYearEnd))
        assertEquals(
            d("2027-12-30"),
            BusinessDayRule.previous(d("2028-01-03"), satSun, kenyaYearEnd),
        )
    }

    @Test
    fun `a weekend bridging two closed days is skipped`() {
        // Fri 24 closed, Sat 25 and Sun 26 weekend, Mon 27 and Tue 28 closed, Wed 29 open.
        assertEquals(d("2027-12-29"), BusinessDayRule.next(d("2027-12-24"), satSun, kenyaYearEnd))
    }

    @Test
    fun `next and previous are strict even when the date is a business day`() {
        assertEquals(d("2027-12-30"), BusinessDayRule.next(d("2027-12-29"), satSun, kenyaYearEnd))
        assertEquals(d("2028-02-28"), BusinessDayRule.previous(d("2028-02-29"), satSun, emptySet()))
    }

    @Test
    fun `a leap day is a day like any other`() {
        assertTrue(BusinessDayRule.isBusinessDay(d("2028-02-29"), satSun, emptySet()))
        assertEquals(d("2028-02-29"), BusinessDayRule.previous(d("2028-03-01"), satSun, emptySet()))
        assertEquals(d("2028-03-01"), BusinessDayRule.next(d("2028-02-29"), satSun, emptySet()))
    }

    @Test
    fun `an empty weekend makes every day a business day unless closed`() {
        assertEquals(d("2027-12-26"), BusinessDayRule.next(d("2027-12-25"), emptySet(), emptySet()))
        assertEquals(
            d("2027-12-27"),
            BusinessDayRule.next(d("2027-12-25"), emptySet(), setOf(d("2027-12-26"))),
        )
    }

    @Test
    fun `a six day weekend leaves a single business day each week`() {
        val sixDays = DayOfWeek.entries.toSet() - DayOfWeek.SUNDAY
        // Saturday 25-12-2027 is weekend; the next business day is Sunday 26-12-2027.
        assertEquals(d("2027-12-26"), BusinessDayRule.next(d("2027-12-25"), sixDays, emptySet()))
        // From Sunday the next business day is the following Sunday, a week later.
        assertEquals(d("2028-01-02"), BusinessDayRule.next(d("2027-12-26"), sixDays, emptySet()))
        assertEquals(
            d("2027-12-26"),
            BusinessDayRule.previous(d("2028-01-02"), sixDays, emptySet()),
        )
    }

    @Test
    fun `no business day within the horizon is null, one on its last day is found`() {
        val start = d("2027-01-01")
        val allYear = (1L..370L).map { start.plusDays(it) }.toSet()
        assertNull(BusinessDayRule.next(start, emptySet(), allYear))
        val last = start.plusDays(370)
        assertEquals(last, BusinessDayRule.next(start, emptySet(), allYear - last))
        assertNull(BusinessDayRule.previous(start, DayOfWeek.entries.toSet(), emptySet()))
    }

    @Test
    fun `the horizon is accepted at its last day and refused one day past`() {
        val start = d("2027-01-01")
        val lastDay = start.plusDays(SEARCH_HORIZON_DAYS)
        // Only day 370 is open: found.
        val closedBeforeLast = (1L until SEARCH_HORIZON_DAYS).map(start::plusDays).toSet()
        assertEquals(lastDay, BusinessDayRule.next(start, emptySet(), closedBeforeLast))
        // Day 370 is also closed, so only day 371 is open: outside the horizon, so null.
        val closedThroughLast = closedBeforeLast + lastDay
        assertNull(BusinessDayRule.next(start, emptySet(), closedThroughLast))
    }

    @Test
    fun `the backward horizon is accepted at its last day and refused one day past`() {
        val start = d("2027-06-01")
        val lastDay = start.minusDays(SEARCH_HORIZON_DAYS)
        val closedAfterLast = (1L until SEARCH_HORIZON_DAYS).map(start::minusDays).toSet()
        assertEquals(lastDay, BusinessDayRule.previous(start, emptySet(), closedAfterLast))
        assertNull(BusinessDayRule.previous(start, emptySet(), closedAfterLast + lastDay))
    }

    @Test
    fun `the forward window is the days after date up to the horizon`() {
        assertEquals(
            d("2028-01-05")..d("2029-01-08"),
            BusinessDayRule.forwardWindow(d("2028-01-04")),
        )
    }

    @Test
    fun `the backward window is from date minus horizon up to but excluding date`() {
        assertEquals(
            d("2025-12-30")..d("2027-01-03"),
            BusinessDayRule.backwardWindow(d("2027-01-04")),
        )
    }

    @Test
    fun `a window that would leave the supported range is refused`() {
        assertFailsWith<IllegalArgumentException> { BusinessDayRule.forwardWindow(LocalDate.MAX) }
        assertFailsWith<IllegalArgumentException> { BusinessDayRule.backwardWindow(LocalDate.MIN) }
        assertFailsWith<IllegalArgumentException> {
            BusinessDayRule.forwardWindow(
                LocalDate.MAX.minusDays(BusinessDayRule.SEARCH_HORIZON_DAYS),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            BusinessDayRule.backwardWindow(
                LocalDate.MIN.plusDays(BusinessDayRule.SEARCH_HORIZON_DAYS),
            )
        }
    }

    @Test
    fun `a date at the margin is accepted and its window stays inside the range`() {
        val margin = BusinessDayRule.SEARCH_HORIZON_DAYS + 1
        assertEquals(
            LocalDate.MAX.minusDays(1),
            BusinessDayRule.forwardWindow(LocalDate.MAX.minusDays(margin)).endInclusive,
        )
        assertEquals(
            LocalDate.MIN.plusDays(1),
            BusinessDayRule.backwardWindow(LocalDate.MIN.plusDays(margin)).start,
        )
    }
}
