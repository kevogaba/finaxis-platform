package com.finaxis.platform.lending.domain

import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The schedule of every interest method against examples worked out by hand (#607, N6). */
class LoanScheduleTests {
    @Test
    fun `flat interest is on the original principal, in equal instalments`() {
        // 12% of 120,000 for a year is 14,400: 10,000 and 1,200 each month.
        val lines = schedule(InterestMethod.FLAT, "120000", "12", 12)
        lines.forEach { assertLine(it, "10000.00", "1200.00") }
        assertEquals(money("0.00"), lines.last().principalAfter)
    }

    @Test
    fun `an annuity has equal instalments, and the last takes the rest`() {
        // 100,000 / ((1 - 1.01^-12) / 0.01) is 8,884.8789.
        val lines = schedule(InterestMethod.REDUCING_ANNUITY, "100000", "12", 12)
        assertLine(lines[0], "7884.88", "1000.00")
        assertLine(lines[1], "7963.73", "921.15")
        assertLine(lines[11], "8796.88", "87.97")
        assertEquals(money("6618.53"), lines.sumOf { it.interestDue })

        val whole = schedule(InterestMethod.REDUCING_ANNUITY, "100000", "12", 12, step = "100")
        assertLine(whole[0], "7900.00", "1000.00")
        assertLine(whole[11], "8622.01", "86.22")
    }

    @Test
    fun `equal principal costs less interest each time`() {
        val lines = schedule(InterestMethod.REDUCING_EQUAL_PRINCIPAL, "120000", "12", 12)
        lines.forEachIndexed { index, line ->
            assertLine(line, "10000.00", "${1200 - index * 100}.00")
        }
    }

    @Test
    fun `a bullet pays the principal with the last instalment`() {
        // 90 and 91 days of 50,000 at 14.6%, which is 20 a day of a year of 365.
        val lines =
            schedule(
                InterestMethod.BULLET,
                "50000",
                "14.6",
                2,
                dayCount = DayCount.ACTUAL_365,
                frequency = RepaymentFrequency.QUARTERLY,
                from = LocalDate.of(2027, 1, 1),
            )
        assertLine(lines[0], "0.00", "1800.00")
        assertLine(lines[1], "50000.00", "1820.00")
        assertLine(schedule(InterestMethod.BULLET, "1000", "12", 1).single(), "1000.00", "10.00")
    }

    @Test
    fun `in grace the principal waits, and interest that waits is due after it`() {
        val lines =
            schedule(
                InterestMethod.REDUCING_EQUAL_PRINCIPAL,
                "10000",
                "12",
                6,
                principalGrace = 2,
                interestGrace = 1,
            )
        assertLine(lines[0], "0.00", "0.00")
        assertEquals(money("100.00"), lines[0].interestEarned)
        assertLine(lines[1], "0.00", "200.00")
        assertEquals(money("100.00"), lines[1].interestEarned)
        assertLine(lines[2], "2500.00", "100.00")
        assertLine(lines[5], "2500.00", "25.00")
    }

    @Test
    fun `without interest only the principal is due`() {
        val lines = schedule(InterestMethod.REDUCING_ANNUITY, "1000", "0", 3, step = "1")
        assertEquals(listOf("333.00", "333.00", "334.00"), lines.map { "${it.principalDue}" })
    }

    @Test
    fun `rounding up never pays a loan off early, and a step too coarse has no schedule`() {
        // 10 in 6 parts is nearest to 2, which would leave nothing for the last instalment.
        val lines =
            schedule(InterestMethod.REDUCING_EQUAL_PRINCIPAL, "10", "0", 6, step = "1")
        assertEquals(listOf("1.00", "5.00"), lines.map { "${it.principalDue}" }.distinct())
        assertNull(
            LoanSchedule.of(
                basis(InterestMethod.REDUCING_EQUAL_PRINCIPAL, "10", "0", 12, step = "1"),
            ),
        )
    }

    @Test
    fun `whatever the terms, the lines add up to the principal and the interest`() {
        val random = Random(SEED)
        var made = 0
        repeat(2_000) {
            val basis = anyBasis(random)
            val lines = LoanSchedule.of(basis) ?: return@repeat
            made++
            assertAddsUp(basis, lines)
        }
        assertTrue(made > 1_800, "Only $made of the schedules could be made.")
    }

    private fun assertAddsUp(
        basis: ScheduleBasis,
        lines: List<ScheduleLine>,
    ) {
        assertEquals(basis.principal, lines.sumOf { it.principalDue }, "$basis")
        assertEquals(lines.sumOf { it.interestEarned }, lines.sumOf { it.interestDue })
        var left = basis.principal
        lines.forEach { line ->
            left -= line.principalDue
            assertEquals(left, line.principalAfter)
            assertTrue(line.principalDue.signum() >= 0 && line.interestDue.signum() >= 0)
        }
        assertEquals(0, lines.last().principalAfter.signum())
        val paying = lines.filter { it.principalDue.signum() > 0 }.dropLast(1)
        when {
            basis.interest.method == InterestMethod.REDUCING_EQUAL_PRINCIPAL -> {
                assertTrue(paying.map { it.principalDue }.distinct().size <= 1)
            }

            basis.interest.method.equalInstalments -> {
                val instalments = paying.map { it.principalDue + it.interestEarned }.distinct()
                assertTrue(instalments.size <= 1, "$instalments")
                assertTrue(instalments.all { it.rem(basis.roundingStep).signum() == 0 })
            }
        }
    }

    private fun anyBasis(random: Random): ScheduleBasis {
        val method = InterestMethod.entries.random(random)
        val instalments = random.nextInt(1, 121)
        val grace =
            if (method == InterestMethod.BULLET) 0 else random.nextInt(minOf(instalments, 4))
        return basis(
            method = method,
            principal = "${random.nextLong(100_000, 500_000_000)}.${random.nextInt(10, 100)}",
            rate = "${random.nextInt(0, 60)}.${random.nextInt(0, 100)}",
            instalments = instalments,
            step = listOf("0.01", "1", "5", "50").random(random),
            principalGrace = grace,
            interestGrace = random.nextInt(grace + 1),
            dayCount = DayCount.entries.random(random),
            frequency = RepaymentFrequency.entries.random(random),
            from = LocalDate.of(2027, 1, 1).plusDays(random.nextLong(0, 1_500)),
        )
    }

    @Suppress("LongParameterList") // Each parameter is one term of the product.
    private fun schedule(
        method: InterestMethod,
        principal: String,
        rate: String,
        instalments: Int,
        step: String = "0.01",
        principalGrace: Int = 0,
        interestGrace: Int = 0,
        dayCount: DayCount = DayCount.THIRTY_360,
        frequency: RepaymentFrequency = RepaymentFrequency.MONTHLY,
        from: LocalDate = LocalDate.of(2027, 1, 15),
    ): List<ScheduleLine> =
        assertNotNull(
            LoanSchedule.of(
                basis(
                    method,
                    principal,
                    rate,
                    instalments,
                    step,
                    principalGrace,
                    interestGrace,
                    dayCount,
                    frequency,
                    from,
                ),
            ),
        )

    @Suppress("LongParameterList") // As above.
    private fun basis(
        method: InterestMethod,
        principal: String,
        rate: String,
        instalments: Int,
        step: String = "0.01",
        principalGrace: Int = 0,
        interestGrace: Int = 0,
        dayCount: DayCount = DayCount.THIRTY_360,
        frequency: RepaymentFrequency = RepaymentFrequency.MONTHLY,
        from: LocalDate = LocalDate.of(2027, 1, 15),
    ) = ScheduleBasis(
        principal = money(principal).setScale(2),
        interest = InterestTerms(method, money(rate), LateInterest.AS_SCHEDULED, dayCount),
        periods = DueDates.of(repayment(frequency), from, instalments),
        principalGrace = principalGrace,
        interestGrace = interestGrace,
        roundingStep = money(step),
        scale = 2,
    )

    private fun assertLine(
        line: ScheduleLine,
        principal: String,
        interest: String,
    ) = assertEquals(
        listOf(principal, interest),
        listOf("${line.principalDue}", "${line.interestDue}"),
        "Instalment ${line.number}",
    )

    private fun money(amount: String) = BigDecimal(amount)

    private companion object {
        const val SEED = 607
    }
}
