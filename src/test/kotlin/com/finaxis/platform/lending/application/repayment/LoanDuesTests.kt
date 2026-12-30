package com.finaxis.platform.lending.application.repayment

import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanDue
import com.finaxis.platform.lending.application.accounts.LoanDues
import com.finaxis.platform.lending.application.accounts.LoanInstalment
import com.finaxis.platform.lending.application.accounts.principalAndInterest
import com.finaxis.platform.lending.application.repayment.RunningLoan.START
import com.finaxis.platform.lending.application.repayment.RunningLoan.loan
import com.finaxis.platform.lending.application.repayment.RunningLoan.parts
import com.finaxis.platform.lending.domain.LoanParts
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What is due on a loan by a day, and how late it is (#611, ADR 0069 N10). */
class LoanDuesTests {
    private val schedule = RunningLoan.schedule()
    private val first = schedule.first()

    @Test
    fun `nothing is due before the first instalment but the charges that are`() {
        val due = on(loan(parts("60000", "300", fees = "50", penalty = "5")), START.plusDays(15))
        assertParts(parts("0", "0", "50", "5"), due.parts)
        assertNull(due.pastDueSince)
        assertEquals(0, due.daysPastDue)
    }

    @Test
    fun `an instalment is due on its day and late after it`() {
        val owed = loan(parts("60000", "600"))
        val due = on(owed, first.dueOn)
        assertParts(LoanParts(first.principalDue, first.interestDue), due.parts)
        assertEquals(first.dueOn to 0, due.pastDueSince to due.daysPastDue)

        assertEquals(10, on(owed, first.dueOn.plusDays(10)).daysPastDue)
    }

    @Test
    fun `whoever paid a few days early is not asked for the days that were missing`() {
        val paid = first.principalAndInterest
        // Twenty-five days of interest were earned, and the rest went to the principal.
        val interest = BigDecimal("500")
        val owed =
            loan(
                parts("${60000.toBigDecimal() - paid + interest}", "95"),
                "${paid - interest}",
                "500",
            )

        val due = on(owed, first.dueOn)

        assertParts(parts("0"), due.parts)
        assertNull(due.pastDueSince)
    }

    @Test
    fun `late interest is no arrears until the last instalment is due`() {
        // The first instalment came late, so interest took more of it than the schedule thought.
        val paid = first.principalAndInterest
        val interest = BigDecimal("900")
        val owed = parts("${60000.toBigDecimal() - paid + interest}", "100")
        val late = loan(owed, "${paid - interest}", "900")

        assertParts(parts("0"), on(late, first.dueOn.plusDays(15)).parts)
        val last = on(late, schedule.last().dueOn)
        assertParts(owed, last.parts)
        assertEquals(schedule[1].dueOn, last.pastDueSince)
    }

    @Test
    fun `the oldest instalment that is not covered counts the days`() {
        val paid = first.principalDue
        val part = loan(parts("${60000.toBigDecimal() - paid}", "1200"), "$paid", "599.99")
        val due = on(part, schedule[1].dueOn.plusDays(3))
        assertEquals(first.dueOn, due.pastDueSince)

        val whole = loan(parts("${60000.toBigDecimal() - paid}", "600"), "$paid", "600")
        assertEquals(schedule[1].dueOn, on(whole, schedule[1].dueOn.plusDays(3)).pastDueSince)
        assertEquals(3, on(whole, schedule[1].dueOn.plusDays(3)).daysPastDue)
    }

    /**
     * Worked out by hand: instalments of 1,120 (1,000 and 120) on the 15th of February, March and
     * April 2027, seen on 20 April.
     */
    @Test
    fun `days past due match the hand-computed cases`() {
        val even =
            schedule.map {
                it.copy(principalDue = BigDecimal("1000"), interestDue = BigDecimal("120"))
            }
        val day = LocalDate.of(2027, 4, 20)
        val cases =
            listOf(
                // Principal and interest that were paid, the days, and what is late.
                Triple("0" to "0", 64, "3360"),
                Triple("999.99" to "120", 64, "2240.01"),
                Triple("1000" to "120", 36, "2240"),
                Triple("1000" to "121", 36, "2239"),
                Triple("2000" to "239.99", 36, "1120.01"),
                Triple("2000" to "240", 5, "1120"),
                Triple("2500" to "360", 5, "500"),
                Triple("3000" to "360", 0, "0"),
                Triple("3700" to "360", 0, "0"),
            )
        cases.forEach { (paid, days, late) ->
            val (principal, interest) = paid
            val left = BigDecimal("60000") - BigDecimal(principal)
            val due = on(loan(parts("$left", "5000"), principal, interest), day, even)
            assertEquals(days, due.daysPastDue, "$paid")
            assertEquals(
                0,
                BigDecimal(late).compareTo(due.parts.principal + due.parts.interest),
                "$paid leaves ${due.parts.principal} and ${due.parts.interest}",
            )
        }
    }

    @Test
    fun `a later day counts the interest and the charges that fall due until then`() {
        val charged = schedule.map { it.copy(feesDue = BigDecimal("50")) }
        val owed = loan(parts("60000", "300", penalty = "5"))
        val today = START.plusDays(15)

        val due = LoanDues.on(owed, charged, today, first.dueOn)

        assertParts(
            LoanParts(first.principalDue, first.interestDue, BigDecimal("50"), BigDecimal("5")),
            due.parts,
        )
    }

    @Test
    fun `never more is due than would clear the loan`() {
        val owed = loan(parts("100", "1.004"))
        assertParts(parts("100", "1"), on(owed, schedule[5].dueOn).parts)
        assertEquals("LoanDue(daysPastDue=0)", on(owed, first.dueOn).toString())
    }

    private fun on(
        loan: LoanAccount,
        day: LocalDate,
        under: List<LoanInstalment> = schedule,
    ): LoanDue = LoanDues.on(loan, under, day)

    private fun assertParts(
        expected: LoanParts,
        actual: LoanParts,
    ) = assertTrue(
        expected.isSameAs(actual),
        listOf(actual.principal, actual.interest, actual.fees, actual.penalty).toString(),
    )
}
