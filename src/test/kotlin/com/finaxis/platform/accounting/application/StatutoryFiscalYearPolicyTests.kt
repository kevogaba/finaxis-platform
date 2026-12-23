package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.AccountingBusinessDate
import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.ExplicitPeriod
import com.finaxis.platform.accounting.domain.FiscalYearLayout
import com.finaxis.platform.accounting.domain.WeekPatternKind
import com.finaxis.platform.common.application.InvalidOperationException
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.Month
import java.time.MonthDay
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The bounds a new fiscal year may have under a statutory start (ADR 0061 D9, A3). */
class StatutoryFiscalYearPolicyTests {
    private var start: MonthDay? = MonthDay.of(Month.JANUARY, 1)
    private var businessDate: LocalDate? = null
    private val previousEnds = mutableListOf<LocalDate>()
    private val laterYears = mutableListOf<Pair<LocalDate, LocalDate>>()
    private val asked = mutableListOf<LocalDate>()

    private val policy =
        StatutoryFiscalYearPolicy(
            { _, date ->
                asked += date
                start
            },
            Years(previousEnds, laterYears),
            Today { businessDate },
        )

    @Test
    fun `with no statutory start any bounds and layout are accepted`() {
        start = null

        require("2027-07-01", "2028-06-30", explicit("2027-07-01", "2028-06-30"))
        require("2027-01-03", "2028-01-01", fourFourFive("2027-01-03"))
    }

    @Test
    fun `a year on the statutory bounds is accepted`() {
        require("2027-01-01", "2027-12-31", calendarMonths(Month.JANUARY))
        require("2027-01-01", "2027-12-31", explicit("2027-01-01", "2027-12-31"))
        require("2027-01-01", "2027-12-31", null)
    }

    @Test
    fun `a year ending on another day is refused`() {
        refuse("2027-07-01", "2028-06-30", calendarMonths(Month.JULY))
        refuse("2027-07-01", "2028-06-30", null)
    }

    @Test
    fun `a week pattern is refused even when its last day fits`() {
        refuse("2027-01-03", "2027-12-31", fourFourFive("2027-01-03"))
    }

    @Test
    fun `a first year may be shorter`() {
        require("2027-12-01", "2027-12-31", explicit("2027-12-01", "2027-12-31"))
        require("2027-12-01", "2027-12-31", null)
    }

    @Test
    fun `a shorter year after a year that ended on the statutory end is refused`() {
        previousEnds += date("2026-12-31")

        refuse("2027-03-01", "2027-12-31", explicit("2027-03-01", "2027-12-31"))
        refuse("2027-03-01", "2027-12-31", null)
    }

    @Test
    fun `a shorter year after a year that ended on another day is the transition year`() {
        previousEnds += date("2027-06-30")

        require("2027-07-01", "2027-12-31", explicit("2027-07-01", "2027-12-31"))
        require("2027-07-01", "2027-12-31", null)
    }

    @Test
    fun `only the directly preceding year decides the transition`() {
        previousEnds += date("2026-06-30")
        previousEnds += date("2026-12-31")

        refuse("2027-03-01", "2027-12-31", null)
    }

    @Test
    fun `a shorter year must start the day after the year before it`() {
        previousEnds += date("2027-06-30")

        refuse("2027-12-01", "2027-12-31", null)
    }

    @Test
    fun `no year may leave a gap before a later short year`() {
        laterYears += date("2027-12-01") to date("2027-12-31")

        refuse("2026-01-01", "2026-12-31", null)
        refuse("2025-12-01", "2025-12-31", null)
    }

    @Test
    fun `a later year that full years can reach does not stop an earlier one`() {
        laterYears += date("2029-01-01") to date("2029-06-30")

        require("2027-01-01", "2027-12-31", null)

        laterYears.clear()
        laterYears += date("2029-07-01") to date("2030-06-30")

        require("2027-01-01", "2027-12-31", null)
    }

    @Test
    fun `the year after a transition is a full statutory year`() {
        previousEnds += date("2027-06-30")
        previousEnds += date("2027-12-31")

        require("2028-01-01", "2028-12-31", calendarMonths(Month.JANUARY))
    }

    @Test
    fun `a year starting before the statutory start is refused`() {
        refuse("2026-12-30", "2027-12-31", explicit("2026-12-30", "2027-12-31"))
        refuse("2026-12-30", "2027-12-31", null)
        previousEnds += date("2026-06-30")
        refuse("2026-12-30", "2027-12-31", null)
    }

    @Test
    fun `a July start holds July to June`() {
        start = MonthDay.of(Month.JULY, 1)

        require("2027-07-01", "2028-06-30", calendarMonths(Month.JULY))
        refuse("2027-01-01", "2027-12-31", calendarMonths(Month.JANUARY))
    }

    @Test
    fun `the pack is read on the later of the year's start and the business date`() {
        businessDate = date("2027-05-15")
        require("2027-01-01", "2027-12-31", null)
        require("2028-01-01", "2028-12-31", null)
        businessDate = null
        require("2027-01-01", "2027-12-31", null)

        assertEquals(
            listOf(date("2027-05-15"), date("2028-01-01"), date("2027-01-01")),
            asked,
        )
    }

    private fun require(
        from: String,
        to: String,
        layout: FiscalYearLayout?,
    ) = policy.requireStatutory(ORG, date(from), date(to), layout)

    private fun refuse(
        from: String,
        to: String,
        layout: FiscalYearLayout?,
    ) {
        val refused =
            assertFailsWith<InvalidOperationException> { require(from, to, layout) }
        assertEquals(PostingErrorCodes.FISCAL_YEAR_NOT_STATUTORY, refused.code)
        val day = requireNotNull(start)
        assertEquals(
            "The organisation's regulatory pack requires a fiscal year that starts on day " +
                DateTimeFormatter.ofPattern("dd-MM").format(day) +
                " and ends the day before; only a first or transition year may be shorter, " +
                "and no gap may be left that a later shorter year makes unfillable.",
            refused.safeDetail,
        )
    }

    private fun date(text: String) = LocalDate.parse(text)

    private fun calendarMonths(month: Month) = FiscalYearLayout.CalendarMonths(2027, month)

    private fun fourFourFive(from: String) =
        FiscalYearLayout.WeekPattern(date(from), WeekPatternKind.FOUR_FOUR_FIVE)

    private fun explicit(
        from: String,
        to: String,
    ) = FiscalYearLayout.Explicit(listOf(ExplicitPeriod(date(from), date(to))))

    private class Years(
        private val ends: List<LocalDate>,
        private val later: List<Pair<LocalDate, LocalDate>>,
    ) : FiscalYearHistory {
        override fun latestYearEndBefore(
            organisationId: UUID,
            date: LocalDate,
        ) = ends.filter { it < date }.maxOrNull()

        override fun earliestYearStartingAfter(
            organisationId: UUID,
            date: LocalDate,
        ) = later
            .filter { it.first > date }
            .minByOrNull { it.first }
            ?.let { FiscalYearSnapshot(organisationId, organisationId, "FY", it.first, it.second) }
    }

    private class Today(
        private val date: () -> LocalDate?,
    ) : AccountingBusinessDateLookup {
        override fun currentBusinessDate(organisationId: UUID) =
            date()?.let { AccountingBusinessDate(organisationId, it, postingAllowed = true) }

        override fun currentBusinessDateForPosting(organisationId: UUID): AccountingBusinessDate =
            error("The statutory check does not lock the business date.")
    }

    private companion object {
        val ORG: UUID = UUID.fromString("00000000-0000-0000-0000-000000000522")
    }
}
