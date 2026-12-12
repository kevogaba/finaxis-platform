package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.ExplicitPeriodRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.FiscalYearLayoutKind
import com.finaxis.platform.accounting.adapter.inbound.web.dto.FiscalYearLayoutRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.requireConsistentFields
import com.finaxis.platform.accounting.domain.WeekPatternKind
import com.finaxis.platform.common.application.InvalidRequestException
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The per-kind field rules of a layout request. The mapping of a valid layout to the planner's is
 * the controller's, and `FiscalCalendarControllerTests` proves each kind's mapping.
 */
class FiscalYearLayoutRequestMappingTests {
    private val start = LocalDate.of(2027, 1, 4)
    private val end = LocalDate.of(2027, 12, 31)

    @Test
    fun `each kind accepts exactly its own fields`() {
        listOf(
            FiscalYearLayoutRequest(
                FiscalYearLayoutKind.CALENDAR_MONTHS,
                startYear = 2027,
                startMonth = 7,
            ),
            FiscalYearLayoutRequest(
                FiscalYearLayoutKind.WEEK_PATTERN,
                startDate = start,
                pattern = WeekPatternKind.FOUR_FOUR_FIVE,
            ),
            FiscalYearLayoutRequest(
                FiscalYearLayoutKind.WEEK_PATTERN,
                startDate = start,
                pattern = WeekPatternKind.THIRTEEN_FOUR_WEEK,
                fiftyThirdWeek = true,
            ),
            FiscalYearLayoutRequest(
                FiscalYearLayoutKind.EXPLICIT,
                periods = listOf(ExplicitPeriodRequest(start, end, "Whole year")),
            ),
            FiscalYearLayoutRequest(
                FiscalYearLayoutKind.UNDIVIDED,
                startDate = start,
                endDate = end,
            ),
        ).forEach { it.requireConsistentFields() }
    }

    @Test
    fun `a missing or foreign field is a validation_failed 400`() {
        listOf(
            FiscalYearLayoutRequest(FiscalYearLayoutKind.CALENDAR_MONTHS, startYear = 2027),
            FiscalYearLayoutRequest(
                FiscalYearLayoutKind.CALENDAR_MONTHS,
                startYear = 2027,
                startMonth = 1,
                startDate = start,
            ),
            FiscalYearLayoutRequest(FiscalYearLayoutKind.WEEK_PATTERN, startDate = start),
            FiscalYearLayoutRequest(
                FiscalYearLayoutKind.WEEK_PATTERN,
                startDate = start,
                pattern = WeekPatternKind.FOUR_FOUR_FIVE,
                endDate = end,
            ),
            FiscalYearLayoutRequest(FiscalYearLayoutKind.EXPLICIT),
            FiscalYearLayoutRequest(
                FiscalYearLayoutKind.EXPLICIT,
                periods = emptyList(),
                startYear = 2027,
            ),
            FiscalYearLayoutRequest(FiscalYearLayoutKind.UNDIVIDED, startDate = start),
            FiscalYearLayoutRequest(
                FiscalYearLayoutKind.UNDIVIDED,
                startDate = start,
                endDate = end,
                fiftyThirdWeek = false,
            ),
        ).forEach { layout ->
            val failure =
                assertFailsWith<InvalidRequestException> { layout.requireConsistentFields() }
            assertEquals("validation_failed", failure.code, layout.toString())
        }
    }
}
