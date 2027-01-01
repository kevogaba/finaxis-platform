package com.finaxis.platform.lending.application.repayment

import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanPayments
import com.finaxis.platform.lending.application.accounts.principalAndInterest
import com.finaxis.platform.lending.application.repayment.RunningLoan.START
import com.finaxis.platform.lending.application.repayment.RunningLoan.loan
import com.finaxis.platform.lending.application.repayment.RunningLoan.parts
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** How far the payments of a loan are, and which comes next (#603, ADR 0069 N10). */
class LoanPaymentsTests {
    private val schedule = RunningLoan.schedule()
    private val first = schedule.first()
    private val second = schedule[1]

    @Test
    fun `a new loan waits for its first instalment`() {
        val payments = on(loan(parts("60000", "100")), START.plusDays(5))

        assertEquals(0 to 12, payments.paid to payments.scheduled)
        assertEquals(first.dueOn, payments.next?.dueOn)
        assertAmount(first.principalAndInterest, payments.next?.amount)
    }

    @Test
    fun `an instalment that falls due today is the next one`() {
        val payments = on(loan(parts("60000", "600")), first.dueOn)

        assertEquals(first.dueOn, payments.next?.dueOn)
        assertAmount(first.principalAndInterest, payments.next?.amount)
    }

    @Test
    fun `what is late is not in the next payment`() {
        val payments = on(loan(parts("60000", "700")), first.dueOn.plusDays(3))

        assertEquals(0, payments.paid)
        assertEquals(second.dueOn, payments.next?.dueOn)
        assertAmount(second.principalAndInterest, payments.next?.amount)
    }

    @Test
    fun `the charges of an instalment that falls due today are in it, charged already or not`() {
        val charged = schedule.map { it.copy(feesDue = FEE) }
        val expected = first.principalAndInterest + FEE
        val before = loan(parts("60000", "600"))
        val after = chargedTo(loan(parts("60000", "600", "50")), first.dueOn)

        listOf(before, after).forEach {
            val next = LoanPayments.of(it, charged, first.dueOn).next
            assertEquals(first.dueOn, next?.dueOn)
            assertAmount(expected, next?.amount)
        }
    }

    @Test
    fun `charges that fell due earlier are not in the instalment of today`() {
        val charged = schedule.map { it.copy(feesDue = FEE) }
        val owed = chargedTo(loan(parts("60000", "1200", "100")), second.dueOn)
        val next = LoanPayments.of(owed, charged, second.dueOn).next

        assertEquals(second.dueOn, next?.dueOn)
        assertAmount(second.principalAndInterest + FEE, next?.amount)
    }

    @Test
    fun `an instalment paid ahead counts as paid, and the next one follows`() {
        val owed =
            loan(
                parts("${BigDecimal("60000") - first.principalDue}"),
                "${first.principalDue}",
                "${first.interestDue}",
            )
        val payments = on(owed, first.dueOn.minusDays(1))

        assertEquals(1, payments.paid)
        assertEquals(second.dueOn, payments.next?.dueOn)
        assertAmount(second.principalAndInterest, payments.next?.amount)
    }

    @Test
    fun `nothing comes after the last instalment`() {
        val payments = on(loan(parts("60000", "9000")), schedule.last().dueOn.plusDays(1))

        assertNull(payments.next)
    }

    private fun chargedTo(
        loan: LoanAccount,
        day: LocalDate,
    ) = loan.copy(
        position =
            loan.position.copy(earnings = loan.position.earnings.copy(feesChargedTo = day)),
    )

    private fun on(
        loan: LoanAccount,
        today: LocalDate,
    ) = LoanPayments.of(loan, schedule, today)

    private fun assertAmount(
        expected: BigDecimal,
        actual: BigDecimal?,
    ) = assertEquals(0, expected.compareTo(actual), "expected $expected, was $actual")

    private companion object {
        val FEE = BigDecimal("50")
    }
}
