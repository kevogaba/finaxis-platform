package com.finaxis.platform.accounting.application.yearend

import com.finaxis.platform.accounting.domain.PostingSide
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ScopeClosePlanTests {
    private fun line(
        code: String,
        signed: String,
    ) = ClearingLine(UUID.randomUUID(), code, BigDecimal(signed))

    @Test
    fun `a clearing line is on the side opposite its balance`() {
        assertEquals(PostingSide.CREDIT, line("5010", "200").side)
        assertEquals(PostingSide.DEBIT, line("4010", "-500").side)
    }

    @Test
    fun `a profit credits retained earnings with credits minus debits`() {
        val plan = ScopeClosePlan(null, listOf(line("4010", "-500"), line("5010", "200")))

        assertEquals(0, BigDecimal("300").compareTo(plan.netEarnings))
        assertEquals(PostingSide.CREDIT, plan.retainedEarningsSide)
    }

    @Test
    fun `a loss debits retained earnings`() {
        val plan = ScopeClosePlan(null, listOf(line("4010", "-100"), line("5010", "160")))

        assertEquals(0, BigDecimal("-60").compareTo(plan.netEarnings))
        assertEquals(PostingSide.DEBIT, plan.retainedEarningsSide)
    }

    @Test
    fun `a scope that breaks even has no retained earnings side`() {
        val plan =
            ScopeClosePlan(UUID.randomUUID(), listOf(line("4010", "-100"), line("5010", "100")))

        assertEquals(0, plan.netEarnings.signum())
        assertNull(plan.retainedEarningsSide)
    }
}
