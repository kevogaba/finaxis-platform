package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.AddFiscalPeriodCommand
import com.finaxis.platform.accounting.application.CreateFiscalYearCommand
import com.finaxis.platform.accounting.application.FiscalCalendarQueryService
import com.finaxis.platform.accounting.application.FiscalCalendarService
import com.finaxis.platform.accounting.application.ListFiscalPeriodsQuery
import com.finaxis.platform.accounting.application.ListFiscalYearsQuery
import com.finaxis.platform.accounting.application.MaterialiseFiscalYearCommand
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.accounting.domain.FiscalYearLayout
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The calendar listings (#363, COA-12): bounded, paginated, tenant-scoped, and a year's closure
 * derived from its periods and never stored.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class FiscalCalendarQueryIntegrationTests(
    private val queries: FiscalCalendarQueryService,
    private val calendar: FiscalCalendarService,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)

    @Test
    fun `a year is closed only when it is fully divided and every period is closed or locked`() {
        val organisationId = organisation("derived")
        val untiled = emptyYear(organisationId, 2026)
        val partial = emptyYear(organisationId, 2027)
        withRequestContext { calendar.addPeriod(january(organisationId, partial, 2027)) }
        val full = materialise(organisationId, 2028)
        val all = withRequestContext { queries.getYear(organisationId, full, ADMIN) }

        // Nothing divided: not closed, however empty.
        assertFalse(summary(organisationId, untiled).status.closed)
        assertFalse(summary(organisationId, untiled).status.fullyDivided)
        // One period, closed, but eleven months of the year nobody divided: not closed.
        setStatuses(partial, FiscalPeriodStatus.CLOSED)
        assertFalse(summary(organisationId, partial).status.closed)
        // Fully divided, nothing closed yet.
        assertFalse(all.status.closed)
        assertEquals(12, all.status.periodCount)
        assertEquals(12, all.status.byStatus.getValue(FiscalPeriodStatus.FUTURE))

        setStatuses(full, FiscalPeriodStatus.OPEN, number = 12)
        setStatuses(full, FiscalPeriodStatus.CLOSED, except = 12)
        assertFalse(summary(organisationId, full).status.closed, "one open period keeps it open")

        setStatuses(full, FiscalPeriodStatus.CLOSED)
        assertTrue(summary(organisationId, full).status.closed)
        assertFalse(summary(organisationId, full).status.locked)

        setStatuses(full, FiscalPeriodStatus.LOCKED)
        assertTrue(summary(organisationId, full).status.closed, "locked is closed and then some")
        assertTrue(summary(organisationId, full).status.locked)
    }

    @Test
    fun `years list newest first, a page at a time, with the total`() {
        val organisationId = organisation("year-pages")
        val first = materialise(organisationId, 2026)
        val second = materialise(organisationId, 2027)
        val third = materialise(organisationId, 2028)

        val page0 =
            withRequestContext {
                queries.listYears(
                    ListFiscalYearsQuery(organisationId, ADMIN, page = 0, pageSize = 2),
                )
            }
        val page1 =
            withRequestContext {
                queries.listYears(
                    ListFiscalYearsQuery(organisationId, ADMIN, page = 1, pageSize = 2),
                )
            }

        assertEquals(listOf(third, second), page0.items.map { it.id })
        assertEquals(listOf(first), page1.items.map { it.id })
        assertEquals(3L, page0.totalItems)
        assertEquals(2, page0.pageSize)
        assertEquals(
            12,
            page0.items
                .first()
                .status.periodCount,
            "each year carries its derived status",
        )
    }

    @Test
    fun `periods list in date order, filtered by year and by status, a page at a time`() {
        val organisationId = organisation("period-pages")
        val first = materialise(organisationId, 2026)
        materialise(organisationId, 2027)
        setStatuses(first, FiscalPeriodStatus.OPEN, number = 3)

        val firstYear =
            withRequestContext {
                queries.listPeriods(
                    ListFiscalPeriodsQuery(
                        organisationId,
                        ADMIN,
                        fiscalYearId = first,
                        pageSize = 5,
                    ),
                )
            }
        val secondPage =
            withRequestContext {
                queries.listPeriods(
                    ListFiscalPeriodsQuery(
                        organisationId,
                        ADMIN,
                        fiscalYearId = first,
                        page = 1,
                        pageSize = 5,
                    ),
                )
            }
        val open =
            withRequestContext {
                queries.listPeriods(
                    ListFiscalPeriodsQuery(organisationId, ADMIN, status = FiscalPeriodStatus.OPEN),
                )
            }
        val everything =
            withRequestContext {
                queries.listPeriods(ListFiscalPeriodsQuery(organisationId, ADMIN, pageSize = 100))
            }

        assertEquals((1..5).toList(), firstYear.items.map { it.number })
        assertEquals((6..10).toList(), secondPage.items.map { it.number })
        assertEquals(12L, firstYear.totalItems)
        assertEquals(listOf(3), open.items.map { it.number })
        assertEquals(1L, open.totalItems)
        assertEquals(24, everything.items.size)
        assertEquals(
            everything.items.map { it.startDate }.sorted(),
            everything.items.map { it.startDate },
        )
        assertEquals("March 2026", firstYear.items.single { it.number == 3 }.name)
    }

    @Test
    fun `a page outside the bounds is refused with a named code and reads nothing`() {
        val organisationId = organisation("bounds")

        listOf(
            ListFiscalYearsQuery(organisationId, ADMIN, page = -1),
            ListFiscalYearsQuery(organisationId, ADMIN, pageSize = 0),
            ListFiscalYearsQuery(organisationId, ADMIN, pageSize = 101),
        ).forEach { query ->
            val failure =
                assertFailsWith<ApplicationException> {
                    withRequestContext {
                        queries.listYears(
                            query,
                        )
                    }
                }
            assertEquals("accounting.fiscal_calendar_page_invalid", failure.code)
        }
        val periodFailure =
            assertFailsWith<ApplicationException> {
                withRequestContext {
                    queries.listPeriods(
                        ListFiscalPeriodsQuery(organisationId, ADMIN, pageSize = 1000),
                    )
                }
            }
        assertEquals("accounting.fiscal_calendar_page_invalid", periodFailure.code)
    }

    @Test
    fun `the last representable page is an empty page and not an overflowed offset`() {
        // #394: the offset was `page * size` in Int, so a page this far out wrapped to a negative
        // OFFSET (PostgreSQL refuses it: a 500) or to an unrelated positive one (the wrong page).
        // In Long it is a real offset past every row, which is an empty page with the true total.
        val organisationId = organisation("overflow")
        materialise(organisationId, 2026)

        listOf(2, 50, 100).forEach { size ->
            val years =
                withRequestContext {
                    queries.listYears(
                        ListFiscalYearsQuery(organisationId, ADMIN, Int.MAX_VALUE, size),
                    )
                }
            val periods =
                withRequestContext {
                    queries.listPeriods(
                        ListFiscalPeriodsQuery(
                            organisationId,
                            ADMIN,
                            page = Int.MAX_VALUE,
                            pageSize = size,
                        ),
                    )
                }

            assertEquals(emptyList(), years.items, "page size $size")
            assertEquals(1L, years.totalItems)
            assertEquals(emptyList(), periods.items, "page size $size")
            assertEquals(12L, periods.totalItems)
        }
    }

    @Test
    fun `every listing is permission gated and tenant scoped`() {
        val organisationId = organisation("gated")
        val other = organisation("gated-other")
        val year = materialise(organisationId, 2027)
        materialise(other, 2027)

        assertFailsWith<ForbiddenOperationException> {
            withRequestContext { queries.listYears(ListFiscalYearsQuery(organisationId, STRANGER)) }
        }
        assertFailsWith<ForbiddenOperationException> {
            withRequestContext {
                queries.listPeriods(
                    ListFiscalPeriodsQuery(organisationId, STRANGER),
                )
            }
        }
        assertFailsWith<ForbiddenOperationException> {
            withRequestContext { queries.getYear(organisationId, year, STRANGER) }
        }
        // Another tenant's year is not found in this one, and its periods are not listed.
        assertFailsWith<ResourceNotFoundException> {
            withRequestContext { queries.getYear(other, year, ADMIN) }
        }
        assertFailsWith<ResourceNotFoundException> {
            withRequestContext {
                queries.listPeriods(ListFiscalPeriodsQuery(other, ADMIN, fiscalYearId = year))
            }
        }
        assertEquals(
            1L,
            withRequestContext { queries.listYears(ListFiscalYearsQuery(other, ADMIN)) }.totalItems,
        )
    }

    private fun summary(
        organisationId: UUID,
        yearId: UUID,
    ) = withRequestContext { queries.getYear(organisationId, yearId, ADMIN) }

    private fun organisation(label: String): UUID =
        tenants.createActiveOrganisation("calendar-query-$label", ADMIN)

    private fun materialise(
        organisationId: UUID,
        year: Int,
    ): UUID =
        withRequestContext {
            calendar
                .materialiseYear(
                    MaterialiseFiscalYearCommand(
                        organisationId,
                        ADMIN,
                        "FY$year",
                        "Financial year $year",
                        FiscalYearLayout.CalendarMonths(year),
                    ),
                ).fiscalYearId
        }

    private fun emptyYear(
        organisationId: UUID,
        year: Int,
    ): UUID =
        withRequestContext {
            calendar.createYear(
                CreateFiscalYearCommand(
                    organisationId,
                    ADMIN,
                    "FY$year",
                    "Financial year $year",
                    LocalDate.of(year, 1, 1),
                    LocalDate.of(year, 12, 31),
                ),
            )
        }

    private fun january(
        organisationId: UUID,
        yearId: UUID,
        year: Int,
    ) = AddFiscalPeriodCommand(
        organisationId,
        ADMIN,
        yearId,
        "January $year",
        LocalDate.of(year, 1, 1),
        LocalDate.of(year, 1, 31),
    )

    /** Sets the status of a year's periods: all of them, one [number], or all [except] one. */
    private fun setStatuses(
        yearId: UUID,
        status: FiscalPeriodStatus,
        number: Int? = null,
        except: Int? = null,
    ) {
        var condition = ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID.eq(yearId)
        if (number != null) {
            condition = condition.and(ACCOUNTING_FISCAL_PERIOD.PERIOD_NUMBER.eq(number))
        }
        if (except != null) {
            condition = condition.and(ACCOUNTING_FISCAL_PERIOD.PERIOD_NUMBER.ne(except))
        }
        dsl
            .update(ACCOUNTING_FISCAL_PERIOD)
            .set(ACCOUNTING_FISCAL_PERIOD.STATUS, status.name)
            .where(condition)
            .execute()
    }

    private companion object {
        /** The `V3` bootstrap administrator: `TENANT_ADMIN` holds every tenant-scope code. */
        val ADMIN: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
        val STRANGER: UUID = UUID.fromString("33333333-3333-3333-3333-333333333333")
    }
}
