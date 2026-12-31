package com.finaxis.platform.lending.application.accounts

import com.finaxis.platform.lending.application.repayment.RunningLoan
import com.finaxis.platform.lending.domain.ChargeBasis
import com.finaxis.platform.lending.domain.ChargeRole
import com.finaxis.platform.lending.domain.ChargeTiming
import com.finaxis.platform.lending.domain.LoanCharge
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.assertEquals

/** Which charges of the instalments fell due (#612, ADR 0069 N8), without a database. */
class LoanDueChargesTests {
    private val schedule =
        RunningLoan.schedule().map { it.copy(feesDue = BigDecimal("100.00")) }
    private val first = schedule.first().dueOn
    private val loan = RunningLoan.loan(RunningLoan.parts("60000"))

    @Test
    fun `an instalment is charged on its due date, once, the oldest first`() {
        val charges = listOf(charge("INSURANCE"))

        assertEquals(emptyList(), due(loan, charges, first.minusDays(1)))
        assertEquals(listOf(first to "100"), due(loan, charges, first))
        val second = schedule[1].dueOn
        assertEquals(listOf(first to "100", second to "100"), due(loan, charges, second))
        assertEquals(listOf(second to "100"), due(loan.chargedTo(first), charges, second))
    }

    @Test
    fun `several charges always add up to what the instalment says`() {
        // 0.05 % of 60,000 is 30; the last one is what is left of the 100.
        val charges = listOf(charge("INSURANCE", "0.05"), charge("LEVY", "9"))

        assertEquals(listOf(first to "30", first to "70"), due(loan, charges, first))
    }

    @Test
    fun `an instalment without charges, or a charge of another moment, adds nothing`() {
        val plain = schedule.map { it.copy(feesDue = BigDecimal.ZERO) }
        val payoff = charge("PAYOFF").copy(timing = ChargeTiming.AT_PAYOFF)

        assertEquals(
            emptyList(),
            LoanDueCharges.of(loan, plain, listOf(charge("LEVY")), REQUESTED, first),
        )
        assertEquals(
            listOf(first to "100"),
            due(loan, listOf(payoff, charge("LEVY")), first),
        )
    }

    private fun due(
        loan: LoanAccount,
        charges: List<LoanCharge>,
        day: LocalDate,
    ): List<Pair<LocalDate, String>> =
        LoanDueCharges
            .of(loan, schedule, charges, REQUESTED, day)
            .map { it.dueOn to it.amount.stripTrailingZeros().toPlainString() }

    private fun LoanAccount.chargedTo(day: LocalDate): LoanAccount =
        copy(position = position.copy(earnings = LoanEarnings(feesChargedTo = day)))

    private fun charge(
        code: String,
        percent: String = "1",
    ) = LoanCharge(
        code = code,
        name = code,
        basis = ChargeBasis.PERCENT,
        value = BigDecimal(percent),
        minimum = null,
        maximum = null,
        timing = ChargeTiming.PERIODIC,
        role = ChargeRole.FEES,
    )

    private companion object {
        val REQUESTED: BigDecimal = RunningLoan.PRINCIPAL
    }
}
