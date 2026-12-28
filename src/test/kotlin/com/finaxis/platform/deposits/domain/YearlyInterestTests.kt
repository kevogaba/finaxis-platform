package com.finaxis.platform.deposits.domain

import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.assertEquals

/** The arithmetic of a declared year (#593, ADR 0068 N6). */
class YearlyInterestTests {
    @Test
    fun `the average basis takes the twelve ends of the months up to the year's end`() {
        val december = LocalDate.of(2027, 12, 31)
        val dates =
            YearlyBasis.WEIGHTED_AVERAGE.balanceDates(LocalDate.of(2027, 1, 1), december)

        assertEquals(12, dates.size)
        assertEquals(LocalDate.of(2027, 1, 31), dates.first())
        assertEquals(LocalDate.of(2027, 2, 28), dates[1])
        assertEquals(december, dates.last())
        assertEquals(
            listOf(december),
            YearlyBasis.YEAR_END_BALANCE.balanceDates(LocalDate.of(2027, 1, 1), december),
        )
    }

    @Test
    fun `a year that ends within a month counts from that day, and a short first year less`() {
        val end = LocalDate.of(2027, 6, 15)
        val whole = YearlyBasis.WEIGHTED_AVERAGE.balanceDates(LocalDate.of(2026, 6, 16), end)
        assertEquals(LocalDate.of(2026, 7, 15) to end, whole.first() to whole.last())
        assertEquals(12, whole.size)

        val short = YearlyBasis.WEIGHTED_AVERAGE.balanceDates(LocalDate.of(2027, 4, 1), end)
        assertEquals(
            listOf(LocalDate.of(2027, 4, 15), LocalDate.of(2027, 5, 15), end),
            short,
        )
    }

    @Test
    fun `interest is rounded down once, from the exact average`() {
        // The stored average alone would give 2.49.
        val sum = BigDecimal("100")
        assertEquals(BigDecimal("33.333333"), YearlyInterest.average(sum, 3))
        assertEquals(
            BigDecimal("2.50"),
            YearlyInterest.gross(sum, 3, BigDecimal("7.5"), "KES"),
        )
        assertEquals(
            BigDecimal("2"),
            YearlyInterest.gross(sum, 3, BigDecimal("7.5"), "UGX"),
        )
        assertEquals(
            BigDecimal("0.00"),
            YearlyInterest.gross(BigDecimal("0.05"), 1, BigDecimal("10"), "KES"),
        )
    }
}
