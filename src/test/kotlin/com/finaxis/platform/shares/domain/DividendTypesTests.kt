package com.finaxis.platform.shares.domain

import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class DividendTypesTests {
    @Test
    fun `the year-end basis looks at one day and the average at twelve month ends`() {
        val yearEnd = LocalDate.of(2092, 12, 31)
        assertEquals(listOf(yearEnd), DividendBasis.YEAR_END_BALANCE.balanceDates(yearEnd))

        val months = DividendBasis.WEIGHTED_AVERAGE.balanceDates(yearEnd)
        assertEquals(12, months.size)
        assertEquals(LocalDate.of(2092, 1, 31), months.first())
        assertEquals(LocalDate.of(2092, 2, 29), months[1], "a leap year")
        assertEquals(yearEnd, months.last())
    }

    @Test
    fun `a year that ends in June or in the middle of a month keeps its own month ends`() {
        val june = DividendBasis.WEIGHTED_AVERAGE.balanceDates(LocalDate.of(2093, 6, 30))
        assertEquals(LocalDate.of(2092, 7, 31), june.first())
        assertEquals(LocalDate.of(2093, 2, 28), june[7])

        val middle = DividendBasis.WEIGHTED_AVERAGE.balanceDates(LocalDate.of(2093, 6, 27))
        assertEquals(LocalDate.of(2092, 7, 27), middle.first())
    }

    @Test
    fun `the gross is rounded down once, from the balances and not from their average`() {
        // 100.03 held on each of 3 of 12 days: 300.09 / 12 is 25.0075, and 7.5 percent is 1.87.
        assertEquals("25.007500", average("300.09", 12))
        assertEquals("1.87", gross("300.09", 12, "7.5"))
        // A third: the average is stored rounded, and 12 percent of 100 is still exactly 1.
        assertEquals("8.333333", average("100", 12))
        assertEquals("1.00", gross("100", 12, "12"))
        assertEquals("0.00", gross("0.19", 1, "5"))
        assertEquals("1", gross("100", 1, "1.99", "UGX"), "a currency with no minor unit")
    }

    private fun average(
        sum: String,
        dates: Int,
    ) = DividendAmounts.average(BigDecimal(sum), dates).toPlainString()

    private fun gross(
        sum: String,
        dates: Int,
        rate: String,
        currency: String = "KES",
    ) = DividendAmounts.gross(BigDecimal(sum), dates, BigDecimal(rate), currency).toPlainString()

    @Test
    fun `a gross divides into the tax, the shares owed and the rest, and never below zero`() {
        fun split(
            gross: String,
            tax: String,
            arrears: String,
            currency: String = "KES",
        ) = DividendAmounts
            .split(BigDecimal(gross), BigDecimal(tax), BigDecimal(arrears), currency)
            .let { listOf(it.withholdingTax, it.arrearsToShares, it.net) }
            .map { it.stripTrailingZeros().toPlainString() }

        assertEquals(listOf("6", "0", "114"), split("120", "5", "0"))
        assertEquals(listOf("6", "50", "64"), split("120", "5", "50"))
        assertEquals(listOf("6", "114", "0"), split("120", "5", "900"))
        assertEquals(listOf("0", "0", "120"), split("120", "0", "-3"))
        // 5% of 10.10 is 0.505, rounded half up to the cent, and of 110 shillings 5.5, to one.
        assertEquals(listOf("0.51", "0", "9.59"), split("10.10", "5", "0"))
        assertEquals(listOf("6", "0", "104"), split("110", "5", "0", "UGX"))
    }
}
