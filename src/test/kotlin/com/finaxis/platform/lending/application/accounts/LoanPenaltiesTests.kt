package com.finaxis.platform.lending.application.accounts

import com.finaxis.platform.lending.application.repayment.RunningLoan
import com.finaxis.platform.lending.domain.ChargeBasis
import com.finaxis.platform.lending.domain.PenaltyBase
import com.finaxis.platform.lending.domain.PenaltyRule
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.assertEquals

/**
 * What late instalments cost (#614, ADR 0069 N8), worked out by hand: twelve instalments of 1,120,
 * of which 1,000 is principal.
 */
class LoanPenaltiesTests {
    private val schedule =
        RunningLoan.schedule().map {
            it.copy(principalDue = BigDecimal("1000"), interestDue = BigDecimal("120"))
        }
    private val first = schedule[0].dueOn
    private val second = schedule[1].dueOn

    @Test
    fun `an instalment costs one penalty when its days of grace are over`() {
        val rule = percent("5", graceDays = 3)

        assertEquals(emptyList(), of(loan(), rule, first.plusDays(3)))
        assertEquals(listOf(on(first, 4, "56")), of(loan(), rule, first.plusDays(4)))
        val seen = loan().seenTo(first.plusDays(4))
        assertEquals(emptyList(), of(seen, rule, first.plusDays(20)), "once is enough")
    }

    @Test
    fun `days that were jumped over are looked at together, for each late instalment`() {
        val rule = percent("5", graceDays = 3)

        assertEquals(
            listOf(on(first, 4, "56"), on(second, 4, "56")),
            of(loan(), rule, second.plusDays(10)),
        )
    }

    @Test
    fun `a monthly penalty comes again while the instalment is late`() {
        val rule = percent("5").copy(monthly = true)
        val day = first.plusDays(1)

        assertEquals(
            listOf(first to day, first to day.plusMonths(1), second to second.plusDays(1)),
            of(loan(), rule, second.plusDays(1)).map { it.first to it.second },
        )
        val seen = loan().seenTo(second.plusDays(1))
        assertEquals(emptyList(), of(seen, rule, second.plusDays(9)))
        assertEquals(3, of(seen, rule, schedule[2].dueOn.plusDays(1)).size)
    }

    @Test
    fun `only what is still late counts, or the principal of it`() {
        // 720 of the first 1,120 are paid, 600 of them principal.
        val partly = loan(principalPaid = "600", interestPaid = "120")
        val day = first.plusDays(1)

        assertEquals(listOf(on(first, 1, "20")), of(partly, percent("5"), day))
        val principal = percent("5").copy(base = PenaltyBase.PRINCIPAL)
        assertEquals(listOf(on(first, 1, "20")), of(partly, principal, day))
        assertEquals(listOf(on(first, 1, "50")), of(loan(), principal, day))
        val flat = PenaltyRule(ChargeBasis.FLAT, BigDecimal("200"), null, 0, false, null)
        assertEquals(listOf(on(first, 1, "200")), of(partly, flat, day))
        val paid = loan(principalPaid = "1000", interestPaid = "120")
        assertEquals(emptyList(), of(paid, flat, day))
    }

    @Test
    fun `an instalment never costs more than its most, waived ones counted`() {
        val rule = percent("5").copy(monthly = true, maximum = BigDecimal("100"))
        val month = first.plusDays(1).plusMonths(1)
        val seen = loan().seenTo(first.plusDays(1))

        val charged = mapOf(first to BigDecimal("56"))
        assertEquals(
            listOf("44", "56"),
            of(seen, rule, month, charged = charged).map { it.third },
        )
        val full = mapOf(first to BigDecimal("100"))
        assertEquals(listOf(second), of(seen, rule, month, charged = full).map { it.first })
    }

    @Test
    fun `the law's limit on a delinquent loan holds for penalties too`() {
        val rule = percent("5")
        val day = second.plusDays(1)

        assertEquals(
            listOf("56", "4"),
            of(loan(), rule, day, limit = limit("60.009")).map { it.third },
        )
        assertEquals(emptyList(), of(loan(), rule, day, limit = limit("0")))
    }

    @Test
    fun `penalties of the days before a loan became delinquent were owed then`() {
        val rule = percent("5")
        val day = second.plusDays(1)
        val limit = limit("30", since = first.plusDays(1))

        // The first 56 raise what was owed to 86, so all of the second fits.
        assertEquals(listOf("56", "56"), of(loan(), rule, day, limit = limit).map { it.third })
        val basis = PenaltyBasis(schedule, rule, emptyMap(), limit)
        val after = limit.with(LoanPenalties.of(loan(), basis, day))
        assertEquals(0, BigDecimal("86").compareTo(after.owedThen))
        assertEquals(0, BigDecimal("56").compareTo(after.chargedSince))
    }

    @Test
    fun `interest that was never earned costs no penalty`() {
        // All that is left is late: 2,000 of principal, and of the 240 of interest only 150.
        val little = RunningLoan.loan(RunningLoan.parts("2000", "150"))
        val none = RunningLoan.loan(RunningLoan.parts("2000"))
        val day = second.plusDays(1)

        assertEquals(
            listOf("112", "103"),
            of(little, percent("10"), day).map { it.third },
        )
        assertEquals(listOf("100", "100"), of(none, percent("10"), day).map { it.third })
        assertEquals(
            listOf(on(first, 1, "100")),
            of(none, percent("10"), second),
            "the instalment of today is not late",
        )
    }

    private fun limit(
        amount: String,
        since: LocalDate = first,
    ) = LoanDelinquency(since, BigDecimal(amount), BigDecimal.ZERO)

    private fun of(
        loan: LoanAccount,
        rule: PenaltyRule,
        today: LocalDate,
        charged: Map<LocalDate, BigDecimal> = emptyMap(),
        limit: LoanDelinquency? = null,
    ): List<Triple<LocalDate, LocalDate, String>> =
        LoanPenalties
            .of(loan, PenaltyBasis(schedule, rule, charged, limit), today)
            .map { Triple(it.dueOn, it.on, it.amount.stripTrailingZeros().toPlainString()) }

    private fun on(
        dueOn: LocalDate,
        days: Long,
        amount: String,
    ) = Triple(dueOn, dueOn.plusDays(days), amount)

    private fun percent(
        value: String,
        graceDays: Int = 0,
    ) = PenaltyRule(
        basis = ChargeBasis.PERCENT,
        value = BigDecimal(value),
        base = PenaltyBase.INSTALMENT,
        graceDays = graceDays,
        monthly = false,
        maximum = null,
    )

    private fun loan(
        principalPaid: String = "0",
        interestPaid: String = "0",
    ): LoanAccount =
        RunningLoan.loan(RunningLoan.parts("60000", "9000"), principalPaid, interestPaid)

    private fun LoanAccount.seenTo(day: LocalDate): LoanAccount =
        copy(position = position.copy(earnings = LoanEarnings(penalisedTo = day)))
}
