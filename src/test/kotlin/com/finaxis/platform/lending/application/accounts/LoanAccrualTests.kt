package com.finaxis.platform.lending.application.accounts

import com.finaxis.platform.lending.application.repayment.RunningLoan
import com.finaxis.platform.lending.domain.ChargeBasis
import com.finaxis.platform.lending.domain.ChargeRole
import com.finaxis.platform.lending.domain.ChargeTiming
import com.finaxis.platform.lending.domain.DayCount
import com.finaxis.platform.lending.domain.InterestMethod
import com.finaxis.platform.lending.domain.InterestTerms
import com.finaxis.platform.lending.domain.LateInterest
import com.finaxis.platform.lending.domain.LoanCharge
import com.finaxis.platform.lending.domain.LoanQuoteTests
import com.finaxis.platform.lending.domain.LoanStatus
import com.finaxis.platform.lending.domain.LoanTerms
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/** What a loan earns day by day (#612, ADR 0069 N7), without a database. */
class LoanAccrualTests {
    @Test
    fun `a loan paid on time earns exactly what its schedule says, whatever counts the days`() {
        DayCount.entries.forEach { dayCount ->
            val terms = terms(dayCount = dayCount)
            val schedule = RunningLoan.schedule(terms)
            var loan = fresh()
            schedule.forEach { line ->
                loan = LoanAccrual.through(loan, basis(terms, schedule), line.dueOn.minusDays(1))
                val what = "$dayCount, instalment ${line.number}"
                assertAmount(line.interestDue, loan.position.owed.interest, what)
                assertEquals(line.dueOn, loan.position.pastDueSince, what)
                assertEquals(0, loan.position.daysPastDue, what)
                loan = loan.paid(line)
            }
            assertAmount(BigDecimal.ZERO, loan.position.owed.principal, "$dayCount")
        }
    }

    @Test
    fun `catching up at once is the same as going day by day`() {
        val terms = terms(dayCount = DayCount.ACTUAL_365)
        val basis = basis(terms)
        val until = START.plusDays(200)

        val once = LoanAccrual.through(fresh(), basis, until)
        val daily =
            (0L..200L).fold(fresh()) { loan, day ->
                LoanAccrual.through(loan, basis, START.plusDays(day))
            }

        assertEquals(daily.position, once.position)
        assertEquals(until, once.position.earnings.accruedTo)
        assertEquals(once.position.owed.interest, once.position.earnings.ahead)
        assertSame(once, LoanAccrual.through(once, basis, until), "a day is earned once")
    }

    @Test
    fun `money that is late costs interest only where the product counts what is really owed`() {
        val actual = terms()
        val scheduled = terms(late = LateInterest.AS_SCHEDULED)
        val end = RunningLoan.schedule(actual).last().dueOn

        // Nothing was ever paid: 60,000 at 1 % a month, or the interest of the schedule.
        assertInterest("7200", LoanAccrual.through(fresh(), basis(actual), end.minusDays(1)))
        val asked = RunningLoan.schedule(scheduled).sumOf { it.interestDue }
        val late = LoanAccrual.through(fresh(), basis(scheduled), end.plusMonths(3))
        assertAmount(asked, late.position.owed.interest, "nothing after the last due date")
        val month = end.plusMonths(1).minusDays(1)
        assertInterest("7800", LoanAccrual.through(fresh(), basis(actual), month))
        assertEquals(RunningLoan.schedule(actual).first().dueOn, late.position.pastDueSince)
    }

    @Test
    fun `flat interest never follows what is owed`() {
        val terms = terms(method = InterestMethod.FLAT)
        val halfPaid = fresh(principal = "30000", principalPaid = "30000")
        val first = RunningLoan.schedule(terms).first()

        val loan = LoanAccrual.through(halfPaid, basis(terms), first.dueOn.minusDays(1))

        assertAmount(first.interestDue, loan.position.owed.interest, "flat")
    }

    @Test
    fun `a loan earns nothing from the day it was stopped, nor when nothing is owed`() {
        val stopped =
            fresh().earning { copy(suspendedFrom = START.plusDays(10)) }
        val loan = LoanAccrual.through(stopped, basis(), START.plusDays(25))

        assertInterest("200", loan)
        assertEquals(START.plusDays(25), loan.position.earnings.accruedTo)
        assertInterest("0", LoanAccrual.through(fresh("0"), basis(), START.plusDays(25)))
        val closed = fresh().copy(status = LoanStatus.CLOSED)
        assertSame(closed, LoanAccrual.through(closed, basis(), START.plusDays(25)))
    }

    @Test
    fun `a delinquent loan costs no more than what was owed when it became so`() {
        val first = RunningLoan.schedule().first().dueOn
        val capped = basis(rule = DelinquencyRule(30, capped = true))

        val before = LoanAccrual.through(fresh(), capped, first.plusDays(29))
        assertNull(before.position.earnings.delinquency)
        val after = LoanAccrual.through(before, capped, first.plusDays(30))
        val delinquency = checkNotNull(after.position.earnings.delinquency)
        assertEquals(first.plusDays(30), delinquency.since)
        assertAmount(before.position.owed.total, delinquency.owedThen, "owed then")
        assertAmount(BigDecimal("20"), delinquency.chargedSince, "charged since")

        val nearly =
            after.earning {
                copy(
                    delinquency =
                        delinquency.copy(chargedSince = delinquency.owedThen - BigDecimal("5")),
                )
            }
        val limited = LoanAccrual.through(nearly, capped, first.plusDays(40))
        assertAmount(BigDecimal("5"), limited.gainedSince(nearly), "the rest of the limit")
        val uncapped = basis(rule = DelinquencyRule(30, capped = false))
        val free = LoanAccrual.through(nearly, uncapped, first.plusDays(40))
        assertAmount(BigDecimal("200"), free.gainedSince(nearly), "no limit")
    }

    @Test
    fun `a loan is no longer delinquent once nothing of it is late`() {
        val line = RunningLoan.schedule().first()
        val rule = basis(rule = DelinquencyRule(30, capped = true))
        val late = LoanAccrual.through(fresh(), rule, line.dueOn.plusDays(35))
        // Two instalments are due by then.
        val paid = late.paid(line).paid(RunningLoan.schedule()[1])

        val after = LoanAccrual.through(paid, rule, line.dueOn.plusDays(36))

        assertNull(after.position.earnings.delinquency)
        assertNull(after.position.pastDueSince)
    }

    @Test
    fun `money that was taken back earned what it gives back, and never more than is owed`() {
        val interest = terms().interest
        val from = START
        val until = START.plusMonths(1)
        val loan = fresh().owing("600")

        fun back(principal: String) =
            LoanAccrual.givenBack(loan, interest, BigDecimal(principal), from, until)

        assertAmount(BigDecimal("300"), back("30000"), "half of it")
        assertAmount(BigDecimal("600"), back("60000"), "all of it")
        val little = fresh().owing("10")
        val most =
            LoanAccrual.givenBack(little, interest, BigDecimal("30000"), from, until)
        assertAmount(BigDecimal("10"), most, "no more than is owed")
    }

    @Test
    fun `money that was taken back gives back nothing for the days the loan was stopped`() {
        val stopped = fresh().owing("40").earning { copy(suspendedFrom = START.plusDays(2)) }

        fun back(from: LocalDate) =
            LoanAccrual.givenBack(
                stopped,
                terms().interest,
                BigDecimal("30000"),
                from,
                START.plusMonths(1),
            )

        assertAmount(BigDecimal("20"), back(START), "half of what two days earned")
        assertAmount(BigDecimal.ZERO, back(START.plusDays(5)), "paid out after the stop")
    }

    @Test
    fun `what was owed when a loan became delinquent has the charges it did not bear yet`() {
        val first = RunningLoan.schedule().first().dueOn
        val rule = DelinquencyRule(30, capped = true)
        val fee = DueLoanCharge(FEE, first, BigDecimal("120"))
        val later = fee.copy(dueOn = first.plusDays(31))
        val basis = basis(rule = rule).copy(pending = listOf(fee, later))

        val late = LoanAccrual.through(fresh(), basis, first.plusDays(40))
        val without = LoanAccrual.through(fresh(), basis(rule = rule), first.plusDays(40))

        assertAmount(
            checkNotNull(without.position.earnings.delinquency).owedThen + fee.amount,
            checkNotNull(late.position.earnings.delinquency).owedThen,
            "owed then",
        )
    }

    @Test
    fun `the end of a period rounds what was really earned, once`() {
        val terms = terms(dayCount = DayCount.ACTUAL_365)
        val line = RunningLoan.schedule(terms).first()
        val period = line.copy(periodFrom = START, dueOn = START.plusDays(30))
        val basis = basis(terms, listOf(period))
        val before = LoanAccrual.through(fresh("1000"), basis, START)
        assertInterest("0.328767", before)
        // 900 of the principal and 0.32 of the interest are paid on the second day.
        val left =
            before.copy(
                position =
                    before.position.copy(
                        owed = RunningLoan.parts("100").copy(interest = BigDecimal("0.008767")),
                    ),
            )

        val end = LoanAccrual.through(left, basis, period.dueOn.minusDays(1))

        // 29 days of 100 at 12 % are 0.953425.
        assertInterest("0.96", end)
    }

    private fun terms(
        method: InterestMethod = InterestMethod.REDUCING_ANNUITY,
        late: LateInterest = LateInterest.ACTUAL_BALANCE,
        dayCount: DayCount = DayCount.THIRTY_360,
    ): LoanTerms =
        LoanQuoteTests.TERMS.copy(
            interest = InterestTerms(method, BigDecimal("12"), late, dayCount),
        )

    /** Without a [rule], a loan that is not late must not ask for one; one that is, has none. */
    private fun basis(
        terms: LoanTerms = terms(),
        schedule: List<LoanInstalment> = RunningLoan.schedule(terms),
        rule: DelinquencyRule = DelinquencyRule(Long.MAX_VALUE, capped = false),
    ) = AccrualBasis(schedule, terms.interest, lazy { rule })

    private fun fresh(
        principal: String = "60000",
        principalPaid: String = "0",
    ): LoanAccount = RunningLoan.loan(RunningLoan.parts(principal), principalPaid)

    private fun LoanAccount.owing(interest: String): LoanAccount =
        copy(
            position =
                position.copy(owed = position.owed.copy(interest = BigDecimal(interest))),
        )

    private fun LoanAccount.earning(change: LoanEarnings.() -> LoanEarnings): LoanAccount =
        copy(position = position.copy(earnings = position.earnings.change()))

    private fun LoanAccount.gainedSince(before: LoanAccount): BigDecimal =
        position.owed.interest - before.position.owed.interest

    /** The loan after [line] was paid. */
    private fun LoanAccount.paid(line: LoanInstalment): LoanAccount =
        copy(
            position =
                position.copy(
                    owed =
                        position.owed.copy(
                            principal = position.owed.principal - line.principalDue,
                            interest = position.owed.interest - line.interestDue,
                        ),
                    scheduledPaid =
                        position.scheduledPaid + line.principalDue + line.interestDue,
                    scheduledPrincipalPaid =
                        position.scheduledPrincipalPaid + line.principalDue,
                ),
        )

    private fun assertInterest(
        expected: String,
        loan: LoanAccount,
    ) = assertAmount(BigDecimal(expected), loan.position.owed.interest, "interest")

    private fun assertAmount(
        expected: BigDecimal,
        actual: BigDecimal,
        what: String,
    ) = assertEquals(0, expected.compareTo(actual), "$what: $expected, not $actual")

    private companion object {
        val START: LocalDate = RunningLoan.START

        val FEE =
            LoanCharge(
                code = "LEDGER",
                name = "Ledger fee",
                basis = ChargeBasis.FLAT,
                value = BigDecimal("120"),
                minimum = null,
                maximum = null,
                timing = ChargeTiming.PERIODIC,
                role = ChargeRole.FEES,
            )
    }
}
