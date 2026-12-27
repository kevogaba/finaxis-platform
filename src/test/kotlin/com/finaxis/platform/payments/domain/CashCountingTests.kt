package com.finaxis.platform.payments.domain

import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a count of notes and coins comes to, and which counts are refused (#570). */
class CashCountingTests {
    @Test
    fun `a count is the sum of each value times how many there are`() {
        val counts = listOf(count("1000", 3), count("50", 4), count("0.50", 5))

        assertEquals(0, BigDecimal("3202.50").compareTo(CashCounting.total(counts)))
        assertEquals(0, BigDecimal.ZERO.compareTo(CashCounting.total(emptyList())))
    }

    @Test
    fun `an empty till is a valid count`() {
        assertTrue(CashCounting.isValid(emptyList(), KNOWN, "KES"))
    }

    @Test
    fun `only the notes and coins the society counts are taken, whatever their scale`() {
        assertTrue(CashCounting.isValid(listOf(count("1000.00", 1)), KNOWN, "KES"))
        assertFalse(CashCounting.isValid(listOf(count("200", 1)), KNOWN, "KES"))
    }

    @Test
    fun `with no list any value of the currency is taken`() {
        assertTrue(CashCounting.isValid(listOf(count("0.25", 1)), emptyList(), "KES"))
        assertFalse(CashCounting.isValid(listOf(count("0.255", 1)), emptyList(), "KES"))
        assertFalse(CashCounting.isValid(listOf(count("0", 1)), emptyList(), "KES"))
    }

    @Test
    fun `a value is named once and counted above zero`() {
        val twice = listOf(count("1000", 1), count("1000.0", 2))

        assertFalse(CashCounting.isValid(twice, KNOWN, "KES"))
        assertFalse(CashCounting.isValid(listOf(count("1000", 0)), KNOWN, "KES"))
        assertFalse(CashCounting.isValid(listOf(count("1000", -1)), KNOWN, "KES"))
    }

    private fun count(
        value: String,
        number: Int,
    ) = CashCount(BigDecimal(value), number)

    private companion object {
        val KNOWN = listOf(BigDecimal("1000"), BigDecimal("50"), BigDecimal("0.50"))
    }
}
