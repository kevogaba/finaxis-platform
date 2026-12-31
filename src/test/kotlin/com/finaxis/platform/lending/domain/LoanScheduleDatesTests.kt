package com.finaxis.platform.lending.domain

import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.test.assertEquals

/** The instalments of a product, without grace. */
internal fun repayment(
    frequency: RepaymentFrequency,
    dueDay: Int? = null,
    firstInstalmentDays: Int = 0,
) = RepaymentTerms(
    frequency = frequency,
    instalmentsMin = 1,
    instalmentsMax = 520,
    principalGrace = 0,
    interestGrace = 0,
    dueDay = dueDay,
    firstInstalmentDays = firstInstalmentDays,
    roundingStep = BigDecimal("0.01"),
    allocationOrder = LoanComponent.entries,
    prepaymentMode = PrepaymentMode.REDUCE_TERM,
)

/** When instalments are due, and what part of a year lies between them (#607, N6). */
class LoanScheduleDatesTests {
    @Test
    fun `instalments are due on the day of the payout, or on the last day of a short month`() {
        assertEquals(
            listOf(day("2028-02-29"), day("2028-03-31"), day("2028-04-30")),
            dates(repayment(RepaymentFrequency.MONTHLY), "2028-01-31"),
        )
        assertEquals(
            listOf(day("2027-04-15"), day("2027-07-15"), day("2027-10-15")),
            dates(repayment(RepaymentFrequency.QUARTERLY), "2027-01-15"),
        )
        assertEquals(
            listOf(day("2027-01-22"), day("2027-01-29"), day("2027-02-05")),
            dates(repayment(RepaymentFrequency.WEEKLY), "2027-01-15"),
        )
        assertEquals(
            listOf(day("2027-01-29"), day("2027-02-12"), day("2027-02-26")),
            dates(repayment(RepaymentFrequency.FORTNIGHTLY), "2027-01-15"),
        )
    }

    @Test
    fun `a fixed due day shortens the first period, and the least days lengthen it`() {
        fun first(
            paidOutOn: String,
            dueDay: Int?,
            leastDays: Int,
            frequency: RepaymentFrequency = RepaymentFrequency.MONTHLY,
        ) = dates(repayment(frequency, dueDay, leastDays), paidOutOn).first()
        assertEquals(day("2027-01-25"), first("2027-01-15", 25, 0))
        assertEquals(day("2027-02-25"), first("2027-01-15", 25, 15))
        assertEquals(day("2027-02-25"), first("2027-01-25", 25, 0))
        assertEquals(day("2027-02-28"), first("2027-01-31", 31, 0))
        assertEquals(day("2027-03-25"), first("2027-01-15", 25, 0, RepaymentFrequency.QUARTERLY))
        assertEquals(day("2027-03-15"), first("2027-01-15", null, 45))
        assertEquals(
            day("2027-02-04"),
            first("2027-01-15", null, 20, RepaymentFrequency.WEEKLY),
        )
    }

    @Test
    fun `each period starts when the one before ends`() {
        val periods = DueDates.of(repayment(RepaymentFrequency.MONTHLY), day("2027-01-31"), 24)
        assertEquals(day("2027-01-31"), periods.first().from)
        assertEquals(periods.dropLast(1).map { it.dueOn }, periods.drop(1).map { it.from })
    }

    @Test
    fun `the periods that are left keep the loan's day of the month`() {
        val monthly = repayment(RepaymentFrequency.MONTHLY)

        fun left(
            next: String,
            terms: RepaymentTerms = monthly,
        ) = DueDates
            .following(terms, day("2026-08-31"), day("2027-02-01"), day(next), INSTALMENTS)
        assertEquals(
            listOf("2027-02-28", "2027-03-31", "2027-04-30").map(::day),
            left("2027-02-28").map { it.dueOn },
        )
        // The old books moved this one to the 15th.
        assertEquals(
            listOf("2027-02-15", "2027-03-15", "2027-04-15").map(::day),
            left("2027-02-15").map { it.dueOn },
        )
        val weekly = left("2027-02-03", repayment(RepaymentFrequency.WEEKLY))
        assertEquals(
            listOf("2027-02-03", "2027-02-10", "2027-02-17").map(::day),
            weekly.map { it.dueOn },
        )
        assertEquals(day("2027-02-01") to weekly[0].dueOn, weekly[0].from to weekly[1].from)
    }

    @Test
    fun `a year is counted as the product says`() {
        fun part(
            count: DayCount,
            from: String,
            until: String,
        ) = count.partOfYear(day(from), day(until))
        assertEquals(YearPart(366, 365), part(DayCount.ACTUAL_365, "2028-01-01", "2029-01-01"))
        assertEquals(YearPart(31, 360), part(DayCount.ACTUAL_360, "2027-01-01", "2027-02-01"))
        assertEquals(YearPart(31, 360), part(DayCount.THIRTY_360, "2027-01-31", "2027-03-01"))
        // 31 days of 2027 and 60 of 2028, a leap year.
        assertEquals(
            YearPart(31L * 366 + 60 * 365, 365L * 366),
            part(DayCount.ACTUAL_ACTUAL, "2027-12-01", "2028-03-01"),
        )
    }

    @Test
    fun `the parts of a time add up to the whole, wherever it is cut`() {
        val from = day("2027-01-29")
        val until = day("2029-03-02")
        DayCount.entries.forEach { count ->
            val whole = count.partOfYear(from, until)
            (0..ChronoUnit.DAYS.between(from, until)).forEach { days ->
                val cut = from.plusDays(days)
                val parts = count.partOfYear(from, cut).parts + count.partOfYear(cut, until).parts
                assertEquals(whole.parts, parts, "$count cut on $cut")
            }
        }
    }

    private fun dates(
        repayment: RepaymentTerms,
        paidOutOn: String,
    ): List<LocalDate> = DueDates.of(repayment, day(paidOutOn), INSTALMENTS).map { it.dueOn }

    private fun day(text: String): LocalDate = LocalDate.parse(text)

    private companion object {
        const val INSTALMENTS = 3
    }
}
