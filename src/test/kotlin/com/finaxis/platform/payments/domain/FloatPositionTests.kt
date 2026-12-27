package com.finaxis.platform.payments.domain

import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals

/** A balance against the limits of its account (#576). */
class FloatPositionTests {
    @Test
    fun `a balance at a limit is within it and one past it is not`() {
        assertEquals(FloatPosition.BELOW, position("99.99"))
        assertEquals(FloatPosition.WITHIN, position("100"))
        assertEquals(FloatPosition.WITHIN, position("500.00"))
        assertEquals(FloatPosition.ABOVE, position("500.01"))
    }

    @Test
    fun `a limit that is not set does not bind`() {
        assertEquals(FloatPosition.WITHIN, FloatPosition.of(BigDecimal("-5"), null, null))
        assertEquals(FloatPosition.ABOVE, FloatPosition.of(BigDecimal.TEN, null, BigDecimal.ONE))
        assertEquals(FloatPosition.BELOW, FloatPosition.of(BigDecimal.ONE, BigDecimal.TEN, null))
    }

    private fun position(balance: String) =
        FloatPosition.of(BigDecimal(balance), BigDecimal("100"), BigDecimal("500"))
}
