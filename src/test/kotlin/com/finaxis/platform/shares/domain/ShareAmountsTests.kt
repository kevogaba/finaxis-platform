package com.finaxis.platform.shares.domain

import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals

class ShareAmountsTests {
    @Test
    fun `an amount fits only at the currency's minor unit and within the column`() {
        assertEquals(true, fits("0.01"))
        assertEquals(true, fits("10.100000"), "trailing zeros are not precision")
        assertEquals(false, fits("0.001"))
        assertEquals(true, fits("99999999999999999.99"))
        assertEquals(false, fits("100000000000000000"), "18 digits before the point")
    }

    @Test
    fun `the cap is judged on the exact quotient, equality included`() {
        assertEquals(true, withinCap("20", "100", "20"))
        assertEquals(false, withinCap("20.01", "100", "20"))
        // A third of the capital is more than 33.33 percent of it, and a rounded share is not.
        assertEquals(false, withinCap("1", "3", "33.33"))
        assertEquals(true, withinCap("1", "3", "33.34"))
    }

    @Test
    fun `only whole shares count`() {
        assertEquals(0L, shares("19.99", "20"))
        assertEquals(1L, shares("20", "20"))
        assertEquals(74L, shares("1499.99", "20"))
    }

    private fun fits(amount: String) = ShareAmounts.fits(BigDecimal(amount), "KES")

    private fun shares(
        paid: String,
        parValue: String,
    ) = ShareAmounts.fullShares(BigDecimal(paid), BigDecimal(parValue))

    private fun withinCap(
        holding: String,
        total: String,
        percent: String,
    ) = ShareAmounts.withinCap(BigDecimal(holding), BigDecimal(total), BigDecimal(percent))
}
