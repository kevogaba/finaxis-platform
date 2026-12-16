package com.finaxis.platform.accounting.application.revaluation

import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals

/** The target and adjustment arithmetic of ADR 0055 decision 1. */
class FxRevaluationPolicyTests {
    @Test
    fun `the target is the balance at the rate rounded half even to the minor unit`() {
        assertEquals(
            BigDecimal("13200.00"),
            FxRevaluationPolicy.target(BigDecimal("100.00"), BigDecimal("132"), 2),
        )
        // 0.125 * 1 is a tie: half-even takes the even neighbour, 0.12, and 0.135 takes 0.14.
        assertEquals(
            BigDecimal("0.12"),
            FxRevaluationPolicy.target(BigDecimal("0.125"), BigDecimal("1"), 2),
        )
        assertEquals(
            BigDecimal("0.14"),
            FxRevaluationPolicy.target(BigDecimal("0.135"), BigDecimal("1"), 2),
        )
        assertEquals(
            BigDecimal("-12800"),
            FxRevaluationPolicy.target(BigDecimal("-100"), BigDecimal("128"), 0),
        )
    }

    @Test
    fun `the adjustment is the target less the carried functional balance, signed`() {
        assertEquals(
            0,
            BigDecimal("200").compareTo(
                FxRevaluationPolicy.adjustment(BigDecimal("13200"), BigDecimal("13000")),
            ),
        )
        assertEquals(
            0,
            BigDecimal("-200").compareTo(
                FxRevaluationPolicy.adjustment(BigDecimal("12800"), BigDecimal("13000")),
            ),
        )
        assertEquals(
            0,
            BigDecimal.ZERO.compareTo(
                FxRevaluationPolicy.adjustment(BigDecimal("13000"), BigDecimal("13000")),
            ),
        )
    }

    @Test
    fun `a line needs an adjustment only when a rate exists and the adjustment is non-zero`() {
        val position =
            RevaluationPosition(
                java.util.UUID.randomUUID(),
                "1020",
                "USD",
                null,
                BigDecimal.ONE,
                BigDecimal.ONE,
            )
        assertEquals(false, RevaluationLine(position, null, null, null).needsAdjustment)
        assertEquals(
            false,
            RevaluationLine(position, null, BigDecimal.ONE, BigDecimal.ZERO).needsAdjustment,
        )
        assertEquals(
            true,
            RevaluationLine(position, null, BigDecimal.ONE, BigDecimal.ONE).needsAdjustment,
        )
    }
}
