package com.finaxis.platform.lending.application.repayment

import com.finaxis.platform.lending.application.accounts.principalAndInterest
import com.finaxis.platform.lending.application.repayment.RunningLoan.START
import com.finaxis.platform.lending.application.repayment.RunningLoan.parts
import com.finaxis.platform.lending.domain.ChargeBasis
import com.finaxis.platform.lending.domain.ChargeRole
import com.finaxis.platform.lending.domain.ChargeTiming
import com.finaxis.platform.lending.domain.InterestMethod
import com.finaxis.platform.lending.domain.LoanCharge
import com.finaxis.platform.lending.domain.LoanComponent
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.LoanQuoteTests
import com.finaxis.platform.lending.domain.LoanTerms
import com.finaxis.platform.lending.domain.PrepaymentMode
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** How money for a loan is divided and what it changes (#611, ADR 0069 N10). */
class LoanRepaymentRulesTests {
    @Test
    fun `the parts of a repayment always come to its amount`() {
        val orders =
            listOf(LoanComponent.entries.toList(), LoanComponent.entries.reversed())
        val amounts = listOf("0.01", "9.99", "50", "750.13", "5000", "12345.67", "60750.11")
        orders.forEach { order ->
            amounts.forEach { amount ->
                val plan = plan(TERMS.ordered(order), amount)
                assertEquals(0, BigDecimal(amount).compareTo(plan.parts.total), "$amount $order")
                val left = OWED + -plan.parts
                assertTrue(left.isOwed, "$amount $order")
            }
        }
    }

    @Test
    fun `the product says what money goes to first`() {
        assertParts(parts("249.88", "700.12", "40", "10"), plan(TERMS, "1000").parts)
        val principalFirst =
            TERMS.ordered(
                listOf(
                    LoanComponent.PRINCIPAL,
                    LoanComponent.INTEREST,
                    LoanComponent.FEE,
                    LoanComponent.PENALTY,
                ),
            )
        val asked = RunningLoan.schedule().first().principalDue
        // Only the principal that is asked for goes first; the rest waits for the interest.
        val expected = LoanParts(principal = asked, interest = BigDecimal("100"))
        assertParts(expected, plan(principalFirst, "${asked + BigDecimal("100")}").parts)
    }

    @Test
    fun `what clears a loan leaves nothing, and a cent more is not taken`() {
        val of = running()
        val clearance = LoanRepaymentRules.clearanceOf(of)
        assertEquals(BigDecimal("60750.12"), clearance.total.stripTrailingZeros())

        val plan = assertNotNull(LoanRepaymentRules.planOf(of, clearance.total))
        val left =
            OWED + -plan.parts + LoanParts(interest = assertNotNull(plan.interestAdjustment))
        assertEquals(0, left.total.signum())
        assertNull(plan.schedule)
        assertNull(LoanRepaymentRules.planOf(of, clearance.total + BigDecimal("0.01")))
        assertFalse("60750" in "$clearance $plan $of")
    }

    @Test
    fun `clearing a loan early costs what the product says, once`() {
        val charged = TERMS.copy(charges = listOf(EARLY))
        val of = running(charged)
        val clearance = LoanRepaymentRules.clearanceOf(of)
        assertEquals(0, BigDecimal("1200").compareTo(clearance.charges.single().amount))

        val whole = assertNotNull(LoanRepaymentRules.planOf(of, clearance.total))
        assertEquals(1, whole.charges.size)
        assertEquals(0, BigDecimal("1240").compareTo(whole.parts.fees))
        // All that was owed but not the charge: the charge is added and stays owed in part.
        val short = assertNotNull(LoanRepaymentRules.planOf(of, BigDecimal("60750.12")))
        assertEquals(1, short.charges.size)
        assertEquals(0, BigDecimal("58800").compareTo(short.parts.principal))
        // Less than that is an ordinary repayment.
        assertTrue(
            assertNotNull(LoanRepaymentRules.planOf(of, BigDecimal("60000"))).charges.isEmpty(),
        )

        val borne = LoanRepaymentRules.clearanceOf(of.copy(chargesTaken = setOf(EARLY.code)))
        assertTrue(borne.charges.isEmpty())
        val late = of.copy(today = START.plusMonths(11))
        assertTrue(LoanRepaymentRules.clearanceOf(late).charges.isEmpty(), "one is left")
    }

    @Test
    fun `money for the next instalment leaves the schedule alone`() {
        val next = RunningLoan.schedule().take(2).sumOf { it.principalAndInterest }
        assertNull(plan(TERMS, "$next").schedule)
        assertNotNull(plan(TERMS, "${next + BigDecimal("50.01")}").schedule)
    }

    @Test
    fun `an early repayment shortens the loan or lowers the instalments`() {
        val before = RunningLoan.schedule().maxOf { it.principalAndInterest }
        val shorter = plan(TERMS.after(PrepaymentMode.REDUCE_TERM), "30000")
        val made = assertNotNull(shorter.schedule)
        assertTrue(made.size < LEFT)
        assertEquals(2, made.first().number)
        assertTrue(made.all { it.principalAndInterest <= before })
        assertOwes(shorter.parts, made.sumOf { it.principalDue })

        val lower = plan(TERMS.after(PrepaymentMode.REDUCE_INSTALMENT), "30000")
        val same = assertNotNull(lower.schedule)
        assertEquals(LEFT, same.size)
        assertTrue(same.maxOf { it.principalAndInterest } < before)
        assertOwes(lower.parts, same.sumOf { it.principalDue })
    }

    @Test
    fun `a loan whose principal comes last keeps its last day`() {
        val bullet =
            TERMS
                .copy(interest = TERMS.interest.copy(method = InterestMethod.BULLET))
                .after(PrepaymentMode.REDUCE_TERM)
        val made = assertNotNull(plan(bullet, "30000").schedule)
        assertEquals(RunningLoan.schedule().last().dueOn, made.last().dueOn)
    }

    private fun assertOwes(
        paid: LoanParts,
        scheduled: BigDecimal,
    ) = assertEquals(0, (OWED.principal - paid.principal).compareTo(scheduled))

    private fun plan(
        terms: LoanTerms,
        amount: String,
    ): RepaymentPlan = assertNotNull(LoanRepaymentRules.planOf(running(terms), BigDecimal(amount)))

    private fun running(terms: LoanTerms = TERMS) =
        RepayableLoan(
            loan = RunningLoan.loan(OWED),
            terms = terms,
            schedule = RunningLoan.schedule(terms),
            chargesTaken = emptySet(),
            today = TODAY,
        )

    private fun LoanTerms.ordered(order: List<LoanComponent>) =
        copy(repayment = repayment.copy(allocationOrder = order))

    private fun LoanTerms.after(mode: PrepaymentMode) =
        copy(repayment = repayment.copy(prepaymentMode = mode))

    private fun assertParts(
        expected: LoanParts,
        actual: LoanParts,
    ) = assertTrue(
        expected.isSameAs(actual),
        listOf(actual.principal, actual.interest, actual.fees, actual.penalty).toString(),
    )

    private companion object {
        /** The first instalment is five days late. */
        val TODAY: LocalDate = START.plusMonths(1).plusDays(5)
        const val LEFT = 11
        val TERMS = LoanQuoteTests.TERMS
        val OWED = parts("60000", "700.123456", "40", "10")
        val EARLY =
            LoanCharge(
                code = "EARLY",
                name = "Early",
                basis = ChargeBasis.PERCENT,
                value = BigDecimal(2),
                minimum = null,
                maximum = null,
                timing = ChargeTiming.AT_PAYOFF,
                role = ChargeRole.FEES,
            )
    }
}
