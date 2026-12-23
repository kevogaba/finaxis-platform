package com.finaxis.platform.accounting.application.reporting

import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.YearMonth
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The comparative's dates (#526): a year earlier, a month's last day staying one. */
class ComparativeDatesTests {
    @Test
    fun `a window maps to the day after the prior year's opening up to the prior year's end`() {
        listOf(
            row("2028-01-01", "2028-02-29", "2027-01-01", "2027-02-28"),
            row("2029-02-01", "2029-02-28", "2028-02-01", "2028-02-29"),
            row("2027-07-01", "2028-06-30", "2026-07-01", "2027-06-30"),
            row("2028-02-29", "2028-02-29", "2027-03-01", "2027-02-28"),
        ).forEach { (window, expected) ->
            assertEquals(expected, ComparativeDates.window(window.first, window.second), "$window")
        }
    }

    @Test
    fun `an as-of date maps to the same day, a month's last day to the month's last day`() {
        assertEquals(date("2027-02-28"), ComparativeDates.priorYear(date("2028-02-29")))
        assertEquals(date("2027-02-28"), ComparativeDates.priorYear(date("2028-02-28")))
        assertEquals(date("2028-02-29"), ComparativeDates.priorYear(date("2029-02-28")))
        assertEquals(date("2026-03-15"), ComparativeDates.priorYear(date("2027-03-15")))
    }

    @Test
    fun `over a leap cycle every window's comparative starts where the prior opening ends`() {
        var from = date("2027-01-01")
        while (from.isBefore(date("2031-01-01"))) {
            val to = from.plusDays(30)
            val (priorFrom, priorTo) = ComparativeDates.window(from, to)
            val opening = ComparativeDates.priorYear(from.minusDays(1))
            assertEquals(opening.plusDays(1), priorFrom, "$from")
            assertTrue(YearMonth.from(priorTo).year == to.year - 1, "$from $priorTo")
            from = from.plusDays(1)
        }
    }

    private fun row(
        from: String,
        to: String,
        priorFrom: String,
        priorTo: String,
    ) = (date(from) to date(to)) to (date(priorFrom) to date(priorTo))

    private fun date(text: String) = LocalDate.parse(text)
}
