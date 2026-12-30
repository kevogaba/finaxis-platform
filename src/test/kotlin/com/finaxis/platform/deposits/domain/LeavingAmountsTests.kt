package com.finaxis.platform.deposits.domain

import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The arithmetic of what a leaving member and their nominees get (#600, ADR 0068 N6, N11). */
class LeavingAmountsTests {
    @Test
    fun `interim interest is a year's rate on the days, rounded down once`() {
        assertEquals(BigDecimal("100.00"), interim("365000", "10"))
        // 1,000 for ten days at 7% is 1.9178.
        assertEquals(BigDecimal("1.91"), interim("10000", "7"))
        assertEquals(BigDecimal("0.00"), interim("-10", "7"))
        assertEquals(BigDecimal("1"), LeavingAmounts.interim(BigDecimal("10000"), SEVEN, "UGX"))
    }

    @Test
    fun `the last nominee takes what rounding leaves, and nobody a part of nothing`() {
        val parts = divide("1000.10", "33.33", "33.33", "33.34")
        assertEquals(listOf("333.33", "333.33", "333.44"), parts)
        assertEquals(listOf("0.01"), divide("0.01", "50", "50"))
        assertEquals(listOf("5"), divide("5", "100"))
    }

    @Test
    fun `nominees share out the whole or nothing is divided`() {
        assertTrue(LeavingAmounts.isWhole(listOf(BigDecimal("60.00"), BigDecimal("40"))))
        assertFalse(LeavingAmounts.isWhole(emptyList()))
        assertFalse(LeavingAmounts.isWhole(listOf(BigDecimal("99.99"))))
        assertFailsWith<IllegalStateException> { divide("10", "60") }
    }

    private fun interim(
        balanceDays: String,
        rate: String,
    ) = LeavingAmounts.interim(BigDecimal(balanceDays), BigDecimal(rate), "KES")

    private fun divide(
        amount: String,
        vararg percents: String,
    ): List<String> =
        LeavingAmounts
            .shareOut(
                BigDecimal(amount),
                percents.mapIndexed { index, percent ->
                    UUID(0, index + 1L) to BigDecimal(percent)
                },
                "KES",
            ).map { it.amount.toPlainString() }

    private companion object {
        val SEVEN = BigDecimal("7")
    }
}
