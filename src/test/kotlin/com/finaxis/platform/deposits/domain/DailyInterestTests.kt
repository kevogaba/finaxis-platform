package com.finaxis.platform.deposits.domain

import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals

/** What savings earn day by day (#592, ADR 0068 N5), to the cent of a cent of a cent. */
class DailyInterestTests {
    @Test
    fun `a day earns a 365th of the yearly rate, to six decimals`() {
        // 10,000 x 3% / 365 = 0.8219178...
        assertEarns("0.821918", "10000", terms())
        assertEarns("0", "0", terms())
        assertEarns("0", "-5", terms())
    }

    @Test
    fun `the day count decides what a year is`() {
        // 10,000 x 3% / 360 and / 366.
        assertEarns("0.833333", "10000", terms().copy(dayCount = DayCount.ACTUAL_360))
        val actual = terms().copy(dayCount = DayCount.ACTUAL_ACTUAL)
        assertEarns("0.819672", "10000", actual, LocalDate.of(2028, 2, 29))
        assertEarns("0.821918", "10000", actual, LocalDate.of(2027, 2, 28))
    }

    @Test
    fun `a table applies its one rate to the whole balance, or each rate to its slice`() {
        val whole = terms("0" to "3.65", "1000" to "7.3")
        // 1,000 x 3.65% / 365 is 0.1 a day, and 7.3% is 0.2.
        assertEarns("0.0999", "999", whole)
        assertEarns("0.2", "1000", whole)
        assertEarns("0.4", "2000", whole)

        val slices = whole.copy(tierMethod = TierMethod.SLICE)
        assertEarns("0.0999", "999", slices)
        assertEarns("0.1", "1000", slices)
        assertEarns("0.3", "2000", slices)
    }

    @Test
    fun `a balance under the product's minimum earns nothing`() {
        val terms = terms().copy(minimumInterestBalance = BigDecimal("500"))
        assertEarns("0", "499.99", terms)
        assertEarns("0.041096", "500", terms)
    }

    @Test
    fun `a day without terms, or with terms without a rate, earns nothing`() {
        val none = DailyInterest { null }
        assertEquals(0, none.on(DAY, BigDecimal("1000")).signum())
        assertEarns("0", "1000", terms().copy(rateTiers = emptyList(), tierMethod = null))
    }

    @Test
    fun `each day earns on what was held at its end, at the rate of that day`() {
        val raised = DAY.plusDays(3)
        val interest =
            DailyInterest { if (it < raised) terms("0" to "3.65") else terms("0" to "7.3") }

        // 1,000 for two days, then 3,000: once at 3.65% and once at 7.3%.
        val earned =
            interest.between(
                DAY,
                raised,
                BigDecimal("3500"),
                listOf(
                    EarningAmount(BigDecimal("2000"), DAY.plusDays(2)),
                    // Paid in after the last day worked out.
                    EarningAmount(BigDecimal("500"), raised.plusDays(1)),
                ),
            )

        assertAmount("1.1", earned) // 0.1 + 0.1 + 0.3 + 0.6
    }

    @Test
    fun `undone money gives back what it had earned, with the tier it lifted the rest to`() {
        val interest = DailyInterest { terms("0" to "3.65", "1000" to "7.3") }
        val undoneOn = DAY.plusDays(3)
        val history =
            listOf(
                EarningAmount(BigDecimal("900"), DAY.minusDays(30)),
                EarningAmount(BigDecimal("100"), DAY, undoneOn),
            )

        // Three days at 7.3% on 1,000 instead of 3.65% on 900.
        assertAmount("0.33", interest.onUndone(undoneOn, history))
        assertAmount("0", interest.onUndone(undoneOn.plusDays(1), history))
    }

    @Test
    fun `two amounts undone on different days take back their own part only`() {
        val interest = DailyInterest { terms("0" to "3.65") }
        val (first, second) = DAY.plusDays(2) to DAY.plusDays(4)
        val history =
            listOf(
                EarningAmount(BigDecimal("1000"), DAY, first),
                EarningAmount(BigDecimal("2000"), DAY, second),
            )

        assertAmount("0.2", interest.onUndone(first, history))
        assertAmount("0.8", interest.onUndone(second, history))
    }

    @Test
    fun `interest is due on the last day of the product's month, quarter or year`() {
        val ends = { payment: InterestPayment ->
            (1..12).filter { month ->
                payment.isDueOn(LocalDate.of(2027, month, 1).plusMonths(1).minusDays(1))
            }
        }
        assertEquals((1..12).toList(), ends(InterestPayment.MONTHLY))
        assertEquals((1..12).toList(), ends(InterestPayment.NONE))
        assertEquals(listOf(3, 6, 9, 12), ends(InterestPayment.QUARTERLY))
        assertEquals(listOf(12), ends(InterestPayment.YEARLY))
        assertEquals(emptyList(), ends(InterestPayment.AT_MATURITY))
        InterestPayment.entries.forEach {
            assertEquals(false, it.isDueOn(LocalDate.of(2027, 12, 30)), it.name)
        }
    }

    private fun assertEarns(
        expected: String,
        balance: String,
        terms: DepositTerms,
        day: LocalDate = DAY,
    ) = assertAmount(expected, DailyInterest { terms }.on(day, BigDecimal(balance)))

    private fun assertAmount(
        expected: String,
        actual: BigDecimal,
    ) = assertEquals(0, BigDecimal(expected).compareTo(actual), "$expected is not $actual")

    private fun terms(vararg tiers: Pair<String, String> = arrayOf("0" to "3")) =
        DepositTerms(
            effectiveFrom = LocalDate.of(2027, 1, 1),
            dayCount = DayCount.ACTUAL_365,
            interestPayment = InterestPayment.MONTHLY,
            mappingSetId = UUID(0, 1),
            rateTiers = tiers.map { (from, rate) -> RateTier(BigDecimal(from), BigDecimal(rate)) },
            tierMethod = TierMethod.WHOLE,
        )

    private companion object {
        val DAY: LocalDate = LocalDate.of(2027, 6, 1)
    }
}
