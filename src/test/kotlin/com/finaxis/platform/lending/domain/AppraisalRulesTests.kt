package com.finaxis.platform.lending.domain

import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What an appraisal judges a loan by (#608, ADR 0069 N5). */
class AppraisalRulesTests {
    @Test
    fun `the stricter of the product's rule and the by-law's counts`() {
        fun limitOf(
            type: AppraisalRuleType,
            product: String?,
            bylaw: String?,
        ) = AppraisalLimits
            .of(
                listOfNotNull(product?.let { AppraisalRule(type, BigDecimal(it)) }),
                listOfNotNull(bylaw?.let { type to BigDecimal(it) }).toMap(),
            ).singleOrNull()
            ?.let { "${it.limit} ${it.source}" }

        val multiple = AppraisalRuleType.DEPOSIT_MULTIPLE
        assertEquals("2 BYLAW", limitOf(multiple, "3", "2"))
        assertEquals("3 PRODUCT", limitOf(multiple, "3", "4"))
        assertEquals("3 PRODUCT", limitOf(multiple, "3", "3"))
        assertEquals("4 BYLAW", limitOf(multiple, null, "4"))
        assertNull(limitOf(multiple, null, null))
        listOf(
            AppraisalRuleType.NET_PAY,
            AppraisalRuleType.TENURE,
            AppraisalRuleType.SHARES,
        ).forEach {
            assertEquals("40 BYLAW", limitOf(it, "33", "40"), it.name)
            assertEquals("33 PRODUCT", limitOf(it, "33", "20"), it.name)
        }
    }

    @Test
    fun `each check passes at its limit and fails beyond it`() {
        // The loan is 90,000 and 8,000 a month; 10,000 is owed already.
        assertVerdicts(AppraisalCheck.DEPOSIT_MULTIPLE, passes = "4", fails = "3.99")
        // 100,000 less 20,000, 5,000, 2,000 and 8,000 leaves 65 percent.
        assertVerdicts(AppraisalCheck.NET_PAY, passes = "65", fails = "65.01")
        assertVerdicts(AppraisalCheck.TENURE, passes = "6", fails = "7")
        assertVerdicts(AppraisalCheck.SHARES, passes = "1000", fails = "1000.01")
        assertVerdicts(AppraisalCheck.EXISTING_LOANS, passes = "2", fails = "1")
        assertVerdicts(AppraisalCheck.SINGLE_BORROWER, passes = "10", fails = "9.99")
    }

    @Test
    fun `an income nobody stated leaves nothing, and arrears fail where the law says so`() {
        val unstated = FIGURES.copy(monthlyIncome = null)
        assertFalse(passes(AppraisalCheck.NET_PAY, "1", unstated))
        assertTrue(passes(AppraisalCheck.IN_DEFAULT, null))
        val late = FIGURES.copy(loans = FIGURES.loans.copy(inDefault = true))
        assertFalse(passes(AppraisalCheck.IN_DEFAULT, null, late))
    }

    @Test
    fun `only the rules of the society itself can be approved against`() {
        assertEquals(
            setOf(AppraisalCheck.SINGLE_BORROWER, AppraisalCheck.IN_DEFAULT),
            AppraisalCheck.entries.filterNot { it.overridable }.toSet(),
        )
        assertFalse("$FIGURES$LOAN${FIGURES.loans}".any(Char::isDigit))
    }

    private fun assertVerdicts(
        check: AppraisalCheck,
        passes: String,
        fails: String,
    ) {
        assertTrue(passes(check, passes), "$check passes at $passes")
        assertFalse(passes(check, fails), "$check fails at $fails")
    }

    private fun passes(
        check: AppraisalCheck,
        limit: String?,
        figures: AppraisalFigures = FIGURES,
    ): Boolean =
        AppraisalRules
            .judge(
                listOf(AppraisalLimit(check, limit?.toBigDecimal(), LimitSource.PRODUCT)),
                figures,
                LOAN,
            ).single()
            .passed

    private companion object {
        val LOAN = AppraisedLoan(BigDecimal("90000"), BigDecimal("8000"))
        val FIGURES =
            AppraisalFigures(
                monthlyIncome = BigDecimal("100000"),
                monthlyDeductions = BigDecimal("20000"),
                otherInstalments = BigDecimal("5000"),
                deposits = BigDecimal("25000"),
                shareCapital = BigDecimal("1000"),
                membershipMonths = 6,
                loans = RunningLoans(BigDecimal("10000"), BigDecimal("2000"), 1, false),
                coreCapital = BigDecimal("1000000"),
            )
    }
}
