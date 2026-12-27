package com.finaxis.platform.payments.domain

import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The amounts the payments columns can hold in a currency (#568). */
class PaymentAmountsTests {
    @Test
    fun `an amount fits when it is not negative, whole minor units and 17 digits at most`() {
        listOf("0", "0.01", "10.5000", "9".repeat(17) + ".99").forEach {
            assertTrue(PaymentAmounts.fits(BigDecimal(it), "KES"), it)
        }
        listOf("-0.01", "0.001", "1" + "0".repeat(17)).forEach {
            assertFalse(PaymentAmounts.fits(BigDecimal(it), "KES"), it)
        }
    }

    @Test
    fun `the minor unit is the currency's own`() {
        assertFalse(PaymentAmounts.fits(BigDecimal("0.5"), "UGX"))
        assertTrue(PaymentAmounts.fits(BigDecimal("500.000000"), "UGX"))
    }

    @Test
    fun `an amount is shown at the minor unit and never rounded`() {
        assertEquals("50.50", PaymentAmounts.atMinorUnit(BigDecimal("50.500000"), "KES").toString())
        assertFailsWith<ArithmeticException> {
            PaymentAmounts.atMinorUnit(BigDecimal("50.501"), "KES")
        }
    }
}
