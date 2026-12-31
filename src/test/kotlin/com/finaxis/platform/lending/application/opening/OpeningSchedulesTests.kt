package com.finaxis.platform.lending.application.opening

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.lending.application.accounts.LoanInstalment
import com.finaxis.platform.lending.domain.ChargeBasis
import com.finaxis.platform.lending.domain.ChargeRole
import com.finaxis.platform.lending.domain.ChargeTiming
import com.finaxis.platform.lending.domain.InterestMethod
import com.finaxis.platform.lending.domain.LoanCharge
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.LoanQuoteTests
import com.finaxis.platform.lending.domain.LoanTerms
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The first schedule of a loan from the old books (#618, ADR 0069 N17), worked out by hand. */
class OpeningSchedulesTests {
    @Test
    fun `equal principal takes the loan's own rate on what is left of it`() {
        val lines = checkNotNull(of(loan(), terms(InterestMethod.REDUCING_EQUAL_PRINCIPAL)))

        assertEquals(LocalDate.of(2093, 6, 1), lines.first().periodFrom)
        assertEquals(
            listOf(6, 7, 8).map { LocalDate.of(2093, it, 30) },
            lines.map { it.dueOn },
        )
        assertEquals(listOf("1000", "1000", "1000"), lines.map { it.principalDue.plain() })
        // 3,000, 2,000 and 1,000 at 24 % for 29, 30 and 30 of 360 days.
        assertEquals(listOf("58", "40", "20"), lines.map { it.interestDue.plain() })
    }

    @Test
    fun `flat interest stays on what was lent`() {
        val lines = checkNotNull(of(loan(), terms(InterestMethod.FLAT)))

        // 12,000 at 24 % for 29, 30 and 30 of 360 days.
        assertEquals(listOf("232", "240", "240"), lines.map { it.interestDue.plain() })
        assertEquals("3000", lines.sumOf { it.principalDue }.plain())
    }

    @Test
    fun `what is overdue comes first, and the accrued rest is asked with the next one`() {
        val since = LocalDate.of(2093, 4, 30)
        val late =
            loan().copy(
                owed = LoanParts(principal = BigDecimal("4000"), interest = BigDecimal("50.005")),
                overdue = OverduePart(BigDecimal("1000"), BigDecimal("30"), since),
            )
        val plain = terms(InterestMethod.REDUCING_EQUAL_PRINCIPAL)
        val graced = plain.copy(repayment = plain.repayment.copy(principalGrace = 2))

        val lines = checkNotNull(of(late, graced))

        assertEquals(listOf(3, 4, 5, 6), lines.map { it.number }, "numbered beyond the grace")
        assertEquals(
            LoanInstalment(
                number = 3,
                periodFrom = late.disbursedOn,
                dueOn = since,
                principalDue = BigDecimal("1000"),
                interestDue = BigDecimal("30"),
                feesDue = BigDecimal.ZERO,
                interestEarned = BigDecimal.ZERO,
            ),
            lines.first(),
        )
        // 20.005 is 20.00 in whole cents.
        assertEquals("78" to "58", lines[1].interestDue.plain() to lines[1].interestEarned.plain())
    }

    @Test
    fun `a periodic charge is on what was lent, and is not asked with what is overdue`() {
        val charge =
            LoanCharge(
                code = "INSURANCE",
                name = "Insurance",
                basis = ChargeBasis.PERCENT,
                value = BigDecimal("0.1"),
                minimum = null,
                maximum = null,
                timing = ChargeTiming.PERIODIC,
                role = ChargeRole.FEES,
            )
        val terms = terms(InterestMethod.FLAT).copy(charges = listOf(charge))

        assertEquals(
            listOf("12", "12", "12"),
            checkNotNull(of(loan(), terms)).map { it.feesDue.plain() },
        )
    }

    @Test
    fun `a loan past its last instalment has one line, and too little to share has none`() {
        val past =
            loan().copy(
                overdue =
                    OverduePart(
                        BigDecimal("3000"),
                        BigDecimal.ZERO,
                        LocalDate.of(2093, 4, 30),
                    ),
                remaining = RemainingInstalments(0, null),
            )
        val terms = terms(InterestMethod.REDUCING_ANNUITY)
        assertEquals(1, of(past, terms)?.size)

        val little = loan().copy(owed = LoanParts(principal = BigDecimal("0.02")))
        assertNull(of(little, terms))
    }

    private fun of(
        loan: OldLoan,
        terms: LoanTerms,
    ) = OpeningSchedules.of(loan, terms, "KES", LocalDate.of(2093, 5, 31))

    private fun terms(method: InterestMethod) =
        LoanQuoteTests.TERMS.let { it.copy(interest = it.interest.copy(method = method)) }

    /** 12,000 at 24 %, of which 3,000 is left in three instalments; nothing is late. */
    private fun loan() =
        OldLoan(
            memberId = uuidV7(),
            loanProductId = uuidV7(),
            number = "OLD-1",
            disbursedOn = LocalDate.of(2092, 11, 30),
            originalPrincipal = BigDecimal("12000"),
            owed = LoanParts(principal = BigDecimal("3000")),
            overdue = OverduePart(BigDecimal.ZERO, BigDecimal.ZERO, null),
            annualRate = BigDecimal("24"),
            remaining = RemainingInstalments(3, LocalDate.of(2093, 6, 30)),
            timesRestructured = 0,
            pledged = BigDecimal.ZERO,
        )

    private fun BigDecimal.plain() = stripTrailingZeros().toPlainString()
}
