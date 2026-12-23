package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.ExplicitPeriod
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.accounting.domain.FiscalPeriodSnapshot
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.accounting.domain.FiscalYearLayout
import com.finaxis.platform.accounting.domain.WeekPatternKind
import com.finaxis.platform.accounting.support.FakeAccountingPermissionGuard
import com.finaxis.platform.accounting.support.NoAmbientContext
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditEventRepository
import com.finaxis.platform.common.audit.AuditService
import org.junit.jupiter.api.Test
import org.springframework.dao.DuplicateKeyException
import java.time.Clock
import java.time.LocalDate
import java.time.Month
import java.time.YearMonth
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The fiscal calendar's creation rules, against an in-memory store: what a layout plans, what
 * `addPeriod` accepts on a year that is not yet fully divided, and what is refused.
 *
 * COA-01's headline is the first test. The generator this replaced cut a 365-day year into twelve
 * equal day blocks, so the second "month" of 2027 ran from 31 January to 1 March.
 */
class FiscalCalendarServiceTests {
    private val store = InMemoryCalendar()
    private val permissions = FakeAccountingPermissionGuard()
    private val audits = AuditService(AuditEventRepository { }, Clock.systemUTC())
    private val statutory =
        StatutoryFiscalYearPolicy({ _, _ -> null }, store, NoBusinessDate)
    private val service =
        FiscalCalendarService(store, permissions, NoAmbientContext, audits, statutory)

    @Test
    fun `a standard calendar year is twelve calendar months`() {
        val year = service.materialiseYear(months(2027))

        val months = (1..12).map { YearMonth.of(2027, it) }
        assertEquals(months.map { it.atDay(1) }, year.periods.map { it.startDate })
        assertEquals(months.map { it.atEndOfMonth() }, year.periods.map { it.endDate })
        assertTrue(year.periods.all { it.status == FiscalPeriodStatus.FUTURE })
    }

    @Test
    fun `a leap year ends February on the 29th and a common year on the 28th`() {
        val leap = service.materialiseYear(months(2028, code = "FY2028"))
        val common = service.materialiseYear(months(2027))

        assertEquals(LocalDate.of(2028, 2, 29), leap.periods[1].endDate)
        assertEquals(LocalDate.of(2027, 2, 28), common.periods[1].endDate)
        assertEquals(LocalDate.of(2028, 12, 31), leap.periods.last().endDate)
    }

    @Test
    fun `a non-January start keeps every period a calendar month and spans the year end`() {
        // July to June, the common public-sector year: the second half belongs to the next
        // calendar year, and the February in it is the leap one.
        val year = service.materialiseYear(months(2027, Month.JULY, "FY2028"))

        assertEquals(LocalDate.of(2027, 7, 1), year.periods.first().startDate)
        assertEquals(LocalDate.of(2028, 6, 30), year.periods.last().endDate)
        (0 until 12).forEach { offset ->
            val month = YearMonth.of(2027, 7).plusMonths(offset.toLong())
            assertEquals(month.atDay(1), year.periods[offset].startDate)
            assertEquals(month.atEndOfMonth(), year.periods[offset].endDate)
        }
        assertEquals(LocalDate.of(2028, 2, 29), year.periods[7].endDate)
        assertEquals("February 2028", store.periodNames()[7])
    }

    @Test
    fun `every start month of a calendar layout is month aligned`() {
        Month.entries.forEachIndexed { index, month ->
            val year = service.materialiseYear(months(2000 + index * 2, month, "FY-$month"))

            year.periods.forEach { period ->
                assertEquals(1, period.startDate.dayOfMonth, "$month ${period.startDate}")
                assertEquals(
                    YearMonth.from(period.startDate).atEndOfMonth(),
                    period.endDate,
                    "$month ${period.startDate}",
                )
            }
            for ((earlier, later) in year.periods.zipWithNext()) {
                assertEquals(earlier.endDate.plusDays(1), later.startDate)
            }
        }
    }

    @Test
    fun `a 4-4-5 year is twelve periods of four, four and five weeks`() {
        val year = service.materialiseYear(weeks(WeekPatternKind.FOUR_FOUR_FIVE))

        assertEquals(12, year.periods.size)
        assertEquals(
            List(4) { listOf(28, 28, 35) }.flatten(),
            year.periods.map { days(it) },
        )
        assertEquals(LocalDate.of(2027, 1, 3), year.periods.first().startDate)
        assertEquals(LocalDate.of(2027, 1, 3).plusDays(364 - 1), year.periods.last().endDate)
    }

    @Test
    fun `a 13 by 4-week year is thirteen periods of 28 days`() {
        val year = service.materialiseYear(weeks(WeekPatternKind.THIRTEEN_FOUR_WEEK))

        assertEquals(List(13) { 28 }, year.periods.map { days(it) })
    }

    @Test
    fun `a 53-week year gives its extra week to the last period`() {
        val four = service.materialiseYear(weeks(WeekPatternKind.FOUR_FOUR_FIVE, extra = true))
        val thirteen =
            service.materialiseYear(
                weeks(
                    WeekPatternKind.THIRTEEN_FOUR_WEEK,
                    extra = true,
                    code = "FY2029",
                    start = LocalDate.of(2029, 1, 7),
                ),
            )

        assertEquals(42, days(four.periods.last()), "4-4-6 in the last quarter")
        assertEquals(35, days(thirteen.periods.last()))
        assertEquals(371, four.periods.sumOf { days(it) })
        assertEquals(371, thirteen.periods.sumOf { days(it) })
    }

    @Test
    fun `explicit boundaries are accepted when contiguous and become the year`() {
        val year =
            service.materialiseYear(
                command(
                    FiscalYearLayout.Explicit(
                        listOf(
                            ExplicitPeriod(
                                LocalDate.of(2027, 4, 1),
                                LocalDate.of(2027, 6, 30),
                                "Q2",
                            ),
                            ExplicitPeriod(LocalDate.of(2027, 7, 1), LocalDate.of(2027, 12, 31)),
                        ),
                    ),
                ),
            )

        assertEquals(2, year.periods.size)
        assertEquals(listOf("Q2", "FY2027 P2"), store.periodNames())
        assertEquals(LocalDate.of(2027, 4, 1), store.years.single().startDate)
        assertEquals(LocalDate.of(2027, 12, 31), store.years.single().endDate)
    }

    @Test
    fun `explicit boundaries with a gap, an overlap or an inverted period are refused`() {
        val gap =
            listOf(
                ExplicitPeriod(LocalDate.of(2027, 1, 1), LocalDate.of(2027, 1, 31)),
                ExplicitPeriod(LocalDate.of(2027, 2, 2), LocalDate.of(2027, 2, 28)),
            )
        val overlap =
            listOf(
                ExplicitPeriod(LocalDate.of(2027, 1, 1), LocalDate.of(2027, 1, 31)),
                ExplicitPeriod(LocalDate.of(2027, 1, 31), LocalDate.of(2027, 2, 28)),
            )
        val inverted = listOf(ExplicitPeriod(LocalDate.of(2027, 2, 1), LocalDate.of(2027, 1, 1)))

        assertEquals("accounting.fiscal_period_not_contiguous", refusal(gap))
        assertEquals("accounting.fiscal_period_not_contiguous", refusal(overlap))
        assertEquals("accounting.fiscal_calendar_bounds_invalid", refusal(inverted))
        assertTrue(store.years.isEmpty(), "a refused plan must create nothing")
    }

    @Test
    fun `explicit layouts refuse no periods, too many, a blank name and an unreportable span`() {
        assertEquals("accounting.fiscal_calendar_period_count_invalid", refusal(emptyList()))
        val tooMany =
            (0 until 54).map {
                ExplicitPeriod(
                    LocalDate.of(2027, 1, 1).plusDays(it.toLong()),
                    LocalDate.of(2027, 1, 1).plusDays(it.toLong()),
                )
            }
        assertEquals("accounting.fiscal_calendar_period_count_invalid", refusal(tooMany))
        assertEquals(
            "accounting.fiscal_period_name_invalid",
            refusal(
                listOf(ExplicitPeriod(LocalDate.of(2027, 1, 1), LocalDate.of(2027, 1, 31), " ")),
            ),
        )
        assertEquals(
            "accounting.fiscal_period_too_long",
            refusal(listOf(ExplicitPeriod(LocalDate.of(2027, 1, 1), LocalDate.of(2028, 1, 2)))),
        )
    }

    @Test
    fun `a layout that cannot be a year is refused with a named code`() {
        val failure =
            assertFailsWith<ApplicationException> {
                service.materialiseYear(command(FiscalYearLayout.CalendarMonths(27)))
            }

        assertEquals("accounting.fiscal_calendar_bounds_invalid", failure.code)
    }

    @Test
    fun `a year code that is already taken or whose dates overlap is refused`() {
        service.materialiseYear(months(2027))

        val sameCode = assertFailsWith<ConflictException> { service.materialiseYear(months(2030)) }
        val overlap =
            assertFailsWith<ConflictException> {
                service.materialiseYear(months(2027, Month.JULY, "FY-OTHER"))
            }

        assertEquals("accounting.fiscal_year_code_taken", sameCode.code)
        assertEquals("accounting.fiscal_year_overlaps", overlap.code)
        assertEquals(1, store.years.size)
    }

    @Test
    fun `addPeriod tiles a year that is not yet fully divided, one period after another`() {
        val yearId = service.createYear(yearOf(2027))

        val january =
            add(yearId, "January 2027", LocalDate.of(2027, 1, 1), LocalDate.of(2027, 1, 31))
        val february =
            add(yearId, "February 2027", LocalDate.of(2027, 2, 1), LocalDate.of(2027, 2, 28))

        assertEquals(LocalDate.of(2027, 1, 31), january.endDate)
        assertEquals(LocalDate.of(2027, 2, 1), february.startDate)
        assertEquals(listOf(1, 2), store.numbersOf(yearId))
    }

    @Test
    fun `addPeriod refuses a gap, an overlap, an out-of-year period and a full year`() {
        val yearId = service.createYear(yearOf(2027))
        add(yearId, "January 2027", LocalDate.of(2027, 1, 1), LocalDate.of(2027, 1, 31))

        val gap = refuseAdd(yearId, LocalDate.of(2027, 2, 2), LocalDate.of(2027, 2, 28))
        val overlap = refuseAdd(yearId, LocalDate.of(2027, 1, 20), LocalDate.of(2027, 2, 28))
        val outside = refuseAdd(yearId, LocalDate.of(2027, 2, 1), LocalDate.of(2028, 1, 31))
        add(yearId, "Rest of 2027", LocalDate.of(2027, 2, 1), LocalDate.of(2027, 12, 31))
        val full = refuseAdd(yearId, LocalDate.of(2028, 1, 1), LocalDate.of(2028, 1, 31))

        assertEquals("accounting.fiscal_period_not_contiguous", gap)
        assertEquals("accounting.fiscal_period_not_contiguous", overlap)
        assertEquals("accounting.fiscal_period_outside_year", outside)
        assertEquals("accounting.fiscal_period_not_contiguous", full)
        assertEquals(listOf(1, 2), store.numbersOf(yearId))
    }

    @Test
    fun `a constraint violation the pre-checks could not see is a named conflict, not a 500`() {
        // Two callers racing past the pre-checks reach the exclusion constraint; whichever loses
        // gets the database's violation, which must surface as the published, retryable code.
        val racing =
            object : FiscalCalendarStore by store {
                override fun createYear(year: NewFiscalYear): UUID =
                    throw DuplicateKeyException("ex_accounting_fiscal_year_no_overlap")
            }
        val racingService =
            FiscalCalendarService(racing, permissions, NoAmbientContext, audits, statutory)

        val failure =
            assertFailsWith<ConflictException> { racingService.materialiseYear(months(2027)) }
        val createFailure =
            assertFailsWith<ConflictException> { racingService.createYear(yearOf(2027)) }

        assertEquals("accounting.fiscal_calendar_conflict", failure.code)
        assertEquals("accounting.fiscal_calendar_conflict", createFailure.code)
    }

    @Test
    fun `a year code or name that is blank or too long is refused before anything is read`() {
        listOf(
            months(2027).copy(code = " "),
            months(2027).copy(code = "C".repeat(33)),
            months(2027).copy(name = ""),
            months(2027).copy(name = "N".repeat(101)),
        ).forEach { command ->
            val failure = assertFailsWith<ApplicationException> { service.materialiseYear(command) }
            assertEquals("accounting.fiscal_year_identity_invalid", failure.code)
        }
        assertTrue(store.years.isEmpty())
    }

    @Test
    fun `addPeriod on a year that does not exist for the tenant is a named 404`() {
        val failure =
            assertFailsWith<ResourceNotFoundException> {
                service.addPeriod(
                    AddFiscalPeriodCommand(
                        ORG,
                        ACTOR,
                        UUID.randomUUID(),
                        "January 2027",
                        LocalDate.of(2027, 1, 1),
                        LocalDate.of(2027, 1, 31),
                    ),
                )
            }

        assertEquals("accounting.fiscal_period_not_found", failure.code)
    }

    @Test
    fun `every creation checks the open permission before reading anything`() {
        permissions.refuse(AccountingPermissions.FISCAL_PERIOD_OPEN)

        assertFailsWith<ForbiddenOperationException> { service.materialiseYear(months(2027)) }
        assertFailsWith<ForbiddenOperationException> { service.createYear(yearOf(2027)) }
        assertFailsWith<ForbiddenOperationException> {
            add(UUID.randomUUID(), "x", LocalDate.of(2027, 1, 1), LocalDate.of(2027, 1, 31))
        }
        assertTrue(store.years.isEmpty())
        assertNull(store.lastPeriodOf(ORG, UUID.randomUUID()))
    }

    private fun refusal(periods: List<ExplicitPeriod>): String =
        assertFailsWith<ApplicationException> {
            service.materialiseYear(command(FiscalYearLayout.Explicit(periods)))
        }.code

    private fun refuseAdd(
        yearId: UUID,
        start: LocalDate,
        end: LocalDate,
    ): String = assertFailsWith<ApplicationException> { add(yearId, "p", start, end) }.code

    private fun add(
        yearId: UUID,
        name: String,
        start: LocalDate,
        end: LocalDate,
    ) = service.addPeriod(AddFiscalPeriodCommand(ORG, ACTOR, yearId, name, start, end))

    private fun days(period: FiscalPeriodSnapshot) =
        (period.endDate.toEpochDay() - period.startDate.toEpochDay() + 1).toInt()

    private fun months(
        year: Int,
        startMonth: Month = Month.JANUARY,
        code: String = "FY2027",
    ) = command(FiscalYearLayout.CalendarMonths(year, startMonth), code)

    private fun weeks(
        pattern: WeekPatternKind,
        extra: Boolean = false,
        code: String = "FY2027",
        start: LocalDate = LocalDate.of(2027, 1, 3),
    ) = command(FiscalYearLayout.WeekPattern(start, pattern, extra), code)

    private fun command(
        layout: FiscalYearLayout,
        code: String = "FY2027",
    ) = MaterialiseFiscalYearCommand(ORG, ACTOR, code, "Financial year $code", layout)

    private fun yearOf(year: Int) =
        CreateFiscalYearCommand(
            ORG,
            ACTOR,
            "FY$year",
            "Financial year $year",
            LocalDate.of(year, 1, 1),
            LocalDate.of(year, 12, 31),
        )

    private object NoBusinessDate : AccountingBusinessDateLookup {
        override fun currentBusinessDate(organisationId: UUID) = null

        override fun currentBusinessDateForPosting(organisationId: UUID) = null
    }

    /** An in-memory calendar that keeps the rules the database constraints keep. */
    private class InMemoryCalendar :
        FiscalCalendarStore,
        FiscalYearHistory {
        val years = mutableListOf<FiscalYearSnapshot>()
        private val periods = mutableListOf<Stored>()

        private data class Stored(
            val yearId: UUID,
            val number: Int,
            val name: String,
            val snapshot: FiscalPeriodSnapshot,
        )

        fun periodNames() = periods.map { it.name }

        fun numbersOf(yearId: UUID) = periods.filter { it.yearId == yearId }.map { it.number }

        override fun createYear(year: NewFiscalYear): UUID {
            val id = UUID.randomUUID()
            years +=
                FiscalYearSnapshot(id, year.organisationId, year.code, year.startDate, year.endDate)
            return id
        }

        override fun createPeriod(period: NewFiscalPeriod): FiscalPeriodSnapshot {
            val snapshot =
                FiscalPeriodSnapshot(
                    FiscalPeriodKey(period.organisationId, UUID.randomUUID()),
                    period.startDate,
                    period.endDate,
                    period.status,
                )
            periods += Stored(period.fiscalYearId, period.number, period.name, snapshot)
            return snapshot
        }

        override fun findYear(
            organisationId: UUID,
            fiscalYearId: UUID,
        ) = years.singleOrNull { it.organisationId == organisationId && it.id == fiscalYearId }

        override fun lockYear(
            organisationId: UUID,
            fiscalYearId: UUID,
        ) = findYear(organisationId, fiscalYearId)

        override fun findYearByCode(
            organisationId: UUID,
            code: String,
        ) = years.singleOrNull { it.organisationId == organisationId && it.code == code }

        override fun findYearOverlapping(
            organisationId: UUID,
            startDate: LocalDate,
            endDate: LocalDate,
        ) = years.firstOrNull {
            it.organisationId == organisationId && it.startDate <= endDate &&
                it.endDate >= startDate
        }

        override fun latestYearEndBefore(
            organisationId: UUID,
            date: LocalDate,
        ) = years
            .filter { it.organisationId == organisationId && it.endDate < date }
            .maxOfOrNull { it.endDate }

        override fun earliestYearStartingAfter(
            organisationId: UUID,
            date: LocalDate,
        ) = years
            .filter { it.organisationId == organisationId && it.startDate > date }
            .minByOrNull { it.startDate }

        override fun lastPeriodOf(
            organisationId: UUID,
            fiscalYearId: UUID,
        ) = periods
            .filter { it.yearId == fiscalYearId }
            .maxByOrNull { it.snapshot.endDate }
            ?.let { FiscalPeriodTail(it.number, it.snapshot.endDate) }

        override fun periodsOf(
            organisationId: UUID,
            fiscalYearId: UUID,
        ) = periods.filter { it.yearId == fiscalYearId }.map { it.snapshot }
    }

    private companion object {
        val ORG: UUID = UUID.fromString("10000000-0000-0000-0000-000000000001")
        val ACTOR: UUID = UUID.fromString("20000000-0000-0000-0000-000000000001")
    }
}
