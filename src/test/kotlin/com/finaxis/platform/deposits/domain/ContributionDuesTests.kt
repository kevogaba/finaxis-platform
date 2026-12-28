package com.finaxis.platform.deposits.domain

import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.time.YearMonth
import kotlin.test.assertEquals

/** What a member owes their monthly deposits (ADR 0068 N4), worked out from what was asked. */
class ContributionDuesTests {
    @Test
    fun `a month is overdue once the next one starts, and paying ahead counts`() {
        val terms = terms(least = listOf(from("2027-01-01", "500")))

        assertDues("0", "500", null, terms.on("2027-01-31", "0"))
        assertDues("500", "1000", "2027-01-01", terms.on("2027-02-01", "0"))
        assertDues("300", "800", "2027-02-01", terms.on("2027-03-15", "700"))
        assertDues("0", "0", null, terms.on("2027-03-15", "5000"))
    }

    @Test
    fun `a month asks what applied on its first day, whatever changed since`() {
        val least = listOf(from("2026-01-01", "500"), from("2027-02-15", "800"))

        // January and February at 500, March at 800.
        assertDues("1000", "1800", "2027-01-01", terms(least = least).on("2027-03-01", "0"))
    }

    @Test
    fun `an agreed amount holds from its month on, and the by-laws' where it is more`() {
        val terms =
            terms(
                agreed = listOf(from("2027-02-01", "2000"), from("2027-04-01", "600")),
                least = listOf(from("2026-01-01", "500"), from("2027-04-01", "700")),
            )

        // 500, 2000, 2000, then 700 because the by-laws ask more than the 600 agreed to.
        assertDues("4500", "5200", "2027-01-01", terms.on("2027-04-30", "0"))
    }

    @Test
    fun `the last amount agreed to for a day counts`() {
        val agreed = listOf(from("2027-01-01", "2000"), from("2027-01-01", "900"))

        assertDues("0", "900", null, terms(agreed = agreed).on("2027-01-01", "0"))
    }

    @Test
    fun `an amount agreed to before the by-laws ask starts what is owed`() {
        val terms =
            terms(
                first = "2027-03",
                agreed = listOf(from("2027-01-01", "100")),
                least = listOf(from("2026-01-01", "500")),
            )

        assertDues("200", "700", "2027-01-01", terms.on("2027-03-01", "0"))
    }

    @Test
    fun `nothing is owed where nothing was asked, or not yet`() {
        assertDues("0", "0", null, terms().on("2027-06-01", "0"))
        val later = terms(first = "2027-07", least = listOf(from("2026-01-01", "500")))
        assertDues("0", "0", null, later.on("2027-06-30", "0"))
    }

    private fun terms(
        first: String = "2027-01",
        agreed: List<MonthlyAmount> = emptyList(),
        least: List<MonthlyAmount> = emptyList(),
    ) = ContributionTerms(YearMonth.parse(first), agreed, least)

    private fun from(
        date: String,
        amount: String,
    ) = MonthlyAmount(LocalDate.parse(date), BigDecimal(amount))

    private fun ContributionTerms.on(
        date: String,
        paid: String,
    ) = duesOn(LocalDate.parse(date), BigDecimal(paid))

    private fun assertDues(
        due: String,
        expected: String,
        since: String?,
        actual: ContributionDues,
    ) = assertEquals(
        ContributionDues(BigDecimal(due), BigDecimal(expected), since?.let(LocalDate::parse)),
        actual,
    )
}
