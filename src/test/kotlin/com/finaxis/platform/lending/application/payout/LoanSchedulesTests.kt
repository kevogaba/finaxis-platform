package com.finaxis.platform.lending.application.payout

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.lending.application.accounts.LoanInstalment
import com.finaxis.platform.lending.domain.ChargeBasis
import com.finaxis.platform.lending.domain.ChargeRole
import com.finaxis.platform.lending.domain.ChargeTiming
import com.finaxis.platform.lending.domain.LoanCharge
import com.finaxis.platform.lending.domain.LoanDrawdown
import com.finaxis.platform.lending.domain.LoanQuoteTests
import com.finaxis.platform.lending.domain.LoanQuotes
import com.finaxis.platform.lending.domain.LoanReferences
import com.finaxis.platform.lending.domain.LoanTerms
import com.finaxis.platform.lending.domain.QuoteRequest
import com.finaxis.platform.lending.domain.QuotedCharge
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The schedules a loan gets from its payouts, and what a payout comes to (#610, N6, N13). */
class LoanSchedulesTests {
    @Test
    fun `the first schedule is of what is paid out, with the charges of each instalment`() {
        val ledger = charge("LEDGER", "50", ChargeTiming.PERIODIC)
        val terms = TERMS.copy(charges = listOf(ledger))

        val lines = first(terms, "60000")

        assertEquals(12, lines.size)
        assertEquals(money("60000.00"), lines.sumOf { it.principalDue })
        assertTrue(lines.all { it.feesDue.compareTo(money("50")) == 0 })
        // One month of 12 % on 60,000.
        assertEquals(money("600.00"), lines.first().interestDue)
        assertEquals(START.plusMonths(1), lines.first().dueOn)
    }

    @Test
    fun `another part is spread over the instalments left, which keep their dates`() {
        val running = first(TERMS, "60000")
        val today = START.plusMonths(2).plusDays(10)

        val lines = assertNotNull(rest(running, "90000", "123.455", today))

        assertEquals((3..12).toList(), lines.map { it.number })
        assertEquals(running.drop(2).map { it.dueOn }, lines.map { it.dueOn })
        assertEquals(today, lines.first().periodFrom)
        assertEquals(money("90000.00"), lines.sumOf { it.principalDue })
        // Twenty days of 12 % on 90,000, and what was earned before.
        assertEquals(money("600.00") + money("123.46"), lines.first().interestDue)
        assertTrue(lines[1].interestDue < money("900"))
    }

    @Test
    fun `an instalment due today is not one that is left`() {
        val running = first(TERMS, "60000")
        val lines = assertNotNull(rest(running, "60000", "0", START.plusMonths(1)))
        assertEquals(2, lines.first().number)
        assertNull(rest(running, "60000", "0", START.plusMonths(12)))
        assertNull(rest(running, "0", "0", START))
    }

    @Test
    fun `what grace is left stays`() {
        val terms =
            TERMS.copy(
                repayment = TERMS.repayment.copy(principalGrace = 3, interestGrace = 2),
            )
        val running = first(terms, "60000")
        val lines =
            assertNotNull(
                LoanSchedules.rest(
                    terms,
                    running,
                    RunningDebt(money("60000"), money("10"), KES),
                    START.plusMonths(1),
                ),
            )
        assertEquals(
            listOf(0, 0, 1),
            lines.take(3).map { it.principalDue.signum() },
        )
        // The interest that waited, and what was accrued before, is due with the first that pays.
        assertEquals(0, lines[0].interestDue.signum())
        assertEquals(money("1210.00"), lines[1].interestDue)
    }

    @Test
    fun `a new schedule starts today, is numbered on and has no grace again`() {
        val terms =
            TERMS.copy(repayment = TERMS.repayment.copy(principalGrace = 3, interestGrace = 2))
        val today = START.plusMonths(4)
        val asked = QuoteRequest(money("40000"), 8, today)
        val quote = assertNotNull(LoanQuotes.of(terms, asked, KES))
        val debt = RunningDebt(money("40000"), money("12.345"), KES)

        val lines = assertNotNull(LoanSchedules.anew(terms, quote, debt, passed = 12))

        assertEquals((13..20).toList(), lines.map { it.number })
        assertEquals(today, lines.first().periodFrom)
        assertEquals(money("40000.00"), lines.sumOf { it.principalDue })
        assertTrue(lines.all { it.principalDue.signum() > 0 })
        // One month of 12 % on 40,000, and what was earned before.
        assertEquals(money("412.34"), lines.first().interestDue)
        assertNull(LoanSchedules.anew(terms, quote, debt.copy(principal = BigDecimal.ZERO), 0))
    }

    @Test
    fun `a charge is held back from what the member gets or added to what they owe`() {
        val drawdown =
            LoanDrawdown(
                money("50000"),
                listOf(
                    QuotedCharge(charge("FEE", "1000", ChargeTiming.DEDUCTED), money("1000")),
                    QuotedCharge(charge("COVER", "500", ChargeTiming.CAPITALISED), money("500")),
                ),
            )
        assertEquals(
            listOf(money("50500"), money("1500"), money("49000")),
            listOf(drawdown.gross, drawdown.charged, drawdown.net),
        )
        assertFalse("50000" in "$drawdown")
    }

    @Test
    fun `a payout names what it posts, and is found by that name`() {
        val id = uuidV7()
        assertEquals("payout:$id:FEE", LoanReferences.payoutCharge(id, "FEE"))
        assertEquals(id, LoanReferences.payoutOf(LoanReferences.payout(id)))
        assertFailsWith<IllegalArgumentException> { LoanReferences.payoutOf("dividend:$id") }
    }

    private fun first(
        terms: LoanTerms,
        principal: String,
    ): List<LoanInstalment> {
        val quote =
            assertNotNull(LoanQuotes.of(terms, QuoteRequest(money(principal), 12, START), KES))
        return assertNotNull(LoanSchedules.first(terms, quote, money(principal), KES))
    }

    private fun rest(
        running: List<LoanInstalment>,
        principal: String,
        accrued: String,
        today: LocalDate,
    ) = LoanSchedules.rest(
        TERMS,
        running,
        RunningDebt(money(principal), money(accrued), KES),
        today,
    )

    private fun charge(
        code: String,
        value: String,
        timing: ChargeTiming,
    ) = LoanCharge(
        code = code,
        name = code,
        basis = ChargeBasis.FLAT,
        value = money(value),
        minimum = null,
        maximum = null,
        timing = timing,
        role = ChargeRole.FEES,
    )

    private fun money(amount: String) = BigDecimal(amount)

    private companion object {
        const val KES = "KES"
        val START: LocalDate = LocalDate.of(2027, 1, 15)
        val TERMS = LoanQuoteTests.TERMS
    }
}
