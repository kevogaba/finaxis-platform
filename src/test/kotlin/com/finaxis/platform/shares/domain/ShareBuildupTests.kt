package com.finaxis.platform.shares.domain

import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Who is behind with their compulsory shares, and since when (#560, ADR 0064 S8, S15). */
class ShareBuildupTests {
    private val admitted = LocalDate.of(2030, 1, 31)
    private val rule = ShareBuildup(BigDecimal("1000"), "KES", BigDecimal("50"), 24)

    private fun behind(
        paid: String,
        today: LocalDate,
        firstPaidOn: LocalDate? = null,
        rule: ShareBuildup = this.rule,
    ) = rule.arrears(admitted, firstPaidOn, BigDecimal(paid), today)

    @Test
    fun `half is due from admission and the rest two years after the first payment`() {
        val none = behind("0", admitted)!!
        assertEquals(ShareBuildupMilestone.INITIAL, none.milestone)
        assertEquals(admitted, none.dueOn)
        assertEquals(0, BigDecimal("500").compareTo(none.shortfall))

        val firstPaid = LocalDate.of(2030, 6, 15)
        val due = LocalDate.of(2032, 6, 15)
        assertNull(behind("500", admitted, firstPaid))
        assertNull(behind("500", due, firstPaid))
        val late = behind("500", due.plusDays(1), firstPaid)!!
        assertEquals(ShareBuildupMilestone.FULL, late.milestone)
        assertEquals(due, late.dueOn)
        assertEquals(0, BigDecimal("500").compareTo(late.shortfall))
        assertNull(behind("1000", due.plusDays(1), firstPaid))
    }

    @Test
    fun `who never paid counts from admission`() {
        val due = LocalDate.of(2032, 1, 31)

        assertEquals(ShareBuildupMilestone.INITIAL, behind("0", due)?.milestone)
        assertEquals(due, behind("0", due.plusDays(1))?.dueOn)
        assertEquals(ShareBuildupMilestone.FULL, behind("0", due.plusDays(1))?.milestone)
    }

    @Test
    fun `a milestone that is not stated is not due`() {
        val long = LocalDate.of(2090, 1, 1)

        assertNull(behind("0", long, rule = rule.copy(initialPercent = null, months = null)))
        assertNull(behind("0", admitted, rule = rule.copy(initialPercent = null)))
        assertEquals(
            ShareBuildupMilestone.INITIAL,
            behind("0", long, rule = rule.copy(months = null))?.milestone,
        )
    }
}
