package com.finaxis.platform.accounting

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.AddFiscalPeriodCommand
import com.finaxis.platform.accounting.application.CreateFiscalYearCommand
import com.finaxis.platform.accounting.application.FiscalCalendarService
import com.finaxis.platform.accounting.application.FiscalCalendarStore
import com.finaxis.platform.accounting.application.FiscalYearHistory
import com.finaxis.platform.accounting.application.MaterialiseFiscalYearCommand
import com.finaxis.platform.accounting.domain.ExplicitPeriod
import com.finaxis.platform.accounting.domain.FiscalCalendarPlanner
import com.finaxis.platform.accounting.domain.FiscalPeriodSnapshot
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.accounting.domain.FiscalYearLayout
import com.finaxis.platform.accounting.domain.WeekPatternKind
import com.finaxis.platform.accounting.support.AccountingAuditScan
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.jooq.JSONB
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDate
import java.time.Month
import java.time.YearMonth
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Fiscal-calendar creation against PostgreSQL: calendar-month-aligned generation (COA-01), a year
 * that is divided one period at a time, and the two invariants no row-local constraint can express.
 *
 * `ex_accounting_fiscal_period_no_overlap` stops two periods of one tenant covering the same date.
 * It cannot say that a period lies **inside its year**, nor that a year's periods leave **no gap**;
 * both are properties of a set of rows, enforced by this service.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class FiscalCalendarIntegrationTests(
    private val calendar: FiscalCalendarService,
    private val store: FiscalCalendarStore,
    private val history: FiscalYearHistory,
    private val transactions: TransactionTemplate,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)

    @Test
    fun `a materialised calendar year is twelve calendar months in the database`() {
        // COA-01: the first generator cut a 365-day year into twelve equal day blocks, so the
        // second "month" of 2027 ran from 31 January to 1 March. Read back from the table, not
        // from the service's return value, so what is asserted is what posting resolves against.
        val organisationId = organisation("months")

        val year =
            withRequestContext { calendar.materialiseYear(months(organisationId, 2027)) }

        val stored = store.periodsOf(organisationId, year.fiscalYearId)
        val expected = (1..12).map { YearMonth.of(2027, it) }
        assertEquals(expected.map { it.atDay(1) }, stored.map { it.startDate })
        assertEquals(expected.map { it.atEndOfMonth() }, stored.map { it.endDate })
        assertTrue(stored.all { it.status == FiscalPeriodStatus.FUTURE })
    }

    @Test
    fun `a July to June year in a leap span is month aligned and contiguous`() {
        val organisationId = organisation("july")

        val year =
            withRequestContext {
                calendar.materialiseYear(months(organisationId, 2027, Month.JULY, "FY2028"))
            }

        val stored = store.periodsOf(organisationId, year.fiscalYearId)
        assertEquals(LocalDate.of(2027, 7, 1), stored.first().startDate)
        assertEquals(LocalDate.of(2028, 6, 30), stored.last().endDate)
        assertEquals(LocalDate.of(2028, 2, 29), stored[7].endDate)
        for ((earlier, later) in stored.zipWithNext()) {
            assertEquals(
                earlier.endDate.plusDays(1),
                later.startDate,
                "periods must be contiguous, so no posting date falls between two of them",
            )
        }
    }

    @Test
    fun `a week pattern year is gapless and ends exactly on its derived last day`() {
        val organisationId = organisation("weeks")

        val year =
            withRequestContext {
                calendar.materialiseYear(
                    MaterialiseFiscalYearCommand(
                        organisationId,
                        ACTOR_ID,
                        "FY2027",
                        "Financial year 2027",
                        FiscalYearLayout.WeekPattern(
                            LocalDate.of(2027, 1, 3),
                            WeekPatternKind.FOUR_FOUR_FIVE,
                        ),
                    ),
                )
            }

        assertEquals(12, year.periods.size)
        assertEquals(LocalDate.of(2027, 1, 3).plusDays(363), year.periods.last().endDate)
    }

    @Test
    fun `the neighbouring years are the tenant's directly preceding and following ones`() {
        val organisationId = organisation("previousend")
        val other = organisation("previousend-other")
        withRequestContext {
            calendar.materialiseYear(months(organisationId, 2027))
            calendar.materialiseYear(months(organisationId, 2028, code = "FY2028"))
            calendar.materialiseYear(months(other, 2029, code = "FY2029"))
        }
        val from2028 = LocalDate.of(2028, 1, 1)
        val from2031 = LocalDate.of(2031, 1, 1)

        assertEquals(
            LocalDate.of(2027, 12, 31),
            history.latestYearEndBefore(organisationId, from2028),
        )
        assertEquals(
            LocalDate.of(2028, 12, 31),
            history.latestYearEndBefore(organisationId, from2031),
        )
        assertNull(history.latestYearEndBefore(organisationId, LocalDate.of(2027, 12, 31)))
        assertEquals(
            LocalDate.of(2028, 1, 1),
            history
                .earliestYearStartingAfter(organisationId, LocalDate.of(2027, 1, 1))
                ?.startDate,
        )
        assertNull(
            history.earliestYearStartingAfter(organisationId, LocalDate.of(2028, 1, 1)),
        )
    }

    @Test
    fun `addPeriod tiles a year that was created empty, in the database`() {
        // The first generator tiled every year it created, so a period added to one always
        // overlapped a period already there and addPeriod could only ever fail.
        val organisationId = organisation("tile")
        val yearId =
            withRequestContext {
                calendar.createYear(
                    CreateFiscalYearCommand(
                        organisationId,
                        ACTOR_ID,
                        "FY2027",
                        "Financial year 2027",
                        LocalDate.of(2027, 1, 1),
                        LocalDate.of(2027, 12, 31),
                    ),
                )
            }

        val january =
            withRequestContext {
                calendar.addPeriod(add(organisationId, yearId, 1, LocalDate.of(2027, 1, 31)))
            }
        val february =
            withRequestContext {
                calendar.addPeriod(add(organisationId, yearId, 2, LocalDate.of(2027, 2, 28)))
            }

        assertEquals(LocalDate.of(2027, 1, 1), january.startDate)
        assertEquals(LocalDate.of(2027, 2, 1), february.startDate)
        assertEquals(2, store.periodsOf(organisationId, yearId).size)
    }

    @Test
    fun `a year appended to one period at a time stops at the period count a layout allows`() {
        // A layout is refused above MAX_PERIODS_PER_YEAR, and the year's reads list that many
        // periods and no more; appending must not be a way round the limit.
        val organisationId = organisation("period-count")
        val yearId = emptyYear(organisationId)
        val yearStart = LocalDate.of(2027, 1, 1)
        val limit = FiscalCalendarPlanner.MAX_PERIODS_PER_YEAR

        fun oneDay(number: Int): AddFiscalPeriodCommand {
            val day = yearStart.plusDays(number - 1L)
            return AddFiscalPeriodCommand(organisationId, ACTOR_ID, yearId, "Day $number", day, day)
        }

        for (number in 1..limit) {
            withRequestContext { calendar.addPeriod(oneDay(number)) }
        }
        val refused =
            assertFailsWith<ApplicationException> {
                withRequestContext { calendar.addPeriod(oneDay(limit + 1)) }
            }

        assertEquals("accounting.fiscal_calendar_period_count_invalid", refused.code)
        assertEquals(limit, store.periodsOf(organisationId, yearId).size)
    }

    @Test
    fun `a period outside its year or not contiguous is refused and nothing is stored`() {
        // The invariant that has no database counterpart. fk_accounting_fiscal_period_year only
        // says the year belongs to the same tenant; a 2028 period under a 2027 year satisfies it,
        // and would then make "the year is closed when all its periods are" unanswerable.
        val organisationId = organisation("containment")
        val yearId = emptyYear(organisationId)

        val outside =
            assertFailsWith<ApplicationException> {
                withRequestContext {
                    calendar.addPeriod(
                        AddFiscalPeriodCommand(
                            organisationId,
                            ACTOR_ID,
                            yearId,
                            "Stray",
                            LocalDate.of(2027, 1, 1),
                            LocalDate.of(2028, 1, 31),
                        ),
                    )
                }
            }
        val gap =
            assertFailsWith<ApplicationException> {
                withRequestContext {
                    calendar.addPeriod(
                        AddFiscalPeriodCommand(
                            organisationId,
                            ACTOR_ID,
                            yearId,
                            "Late start",
                            LocalDate.of(2027, 1, 5),
                            LocalDate.of(2027, 1, 31),
                        ),
                    )
                }
            }

        assertEquals("accounting.fiscal_period_outside_year", outside.code)
        assertEquals("accounting.fiscal_period_not_contiguous", gap.code)
        assertTrue(store.periodsOf(organisationId, yearId).isEmpty())
    }

    @Test
    fun `two callers appending to one year serialise and the second is refused`() {
        // Both read the same empty year and both want January. The year row lock makes the second
        // wait for the first and then see its period, so exactly one wins and the loser gets the
        // named refusal rather than a raw constraint violation.
        val organisationId = organisation("append-race")
        val yearId = emptyYear(organisationId)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val start = CountDownLatch(1)
            val outcomes =
                List(2) {
                    pool.submit<String> {
                        start.await()
                        try {
                            withRequestContext {
                                calendar.addPeriod(
                                    add(organisationId, yearId, 1, LocalDate.of(2027, 1, 31)),
                                )
                            }
                            "ok"
                        } catch (ex: ApplicationException) {
                            ex.code
                        }
                    }
                }
            start.countDown()

            val results = outcomes.map { it.get(30, TimeUnit.SECONDS) }

            assertEquals(listOf("accounting.fiscal_period_not_contiguous", "ok"), results.sorted())
            assertEquals(1, store.periodsOf(organisationId, yearId).size)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `a duplicate year code and an overlapping year are named conflicts`() {
        val organisationId = organisation("year-conflicts")
        withRequestContext { calendar.materialiseYear(months(organisationId, 2027)) }

        val code =
            assertFailsWith<ConflictException> {
                withRequestContext { calendar.materialiseYear(months(organisationId, 2030)) }
            }
        val overlap =
            assertFailsWith<ConflictException> {
                withRequestContext {
                    calendar.materialiseYear(months(organisationId, 2027, Month.JULY, "FY-X"))
                }
            }

        assertEquals("accounting.fiscal_year_code_taken", code.code)
        assertEquals("accounting.fiscal_year_overlaps", overlap.code)
    }

    @Test
    fun `a refused plan leaves no year behind`() {
        val organisationId = organisation("atomic")

        assertFailsWith<ApplicationException> {
            withRequestContext {
                calendar.materialiseYear(
                    MaterialiseFiscalYearCommand(
                        organisationId,
                        ACTOR_ID,
                        "FY2027",
                        "Financial year 2027",
                        FiscalYearLayout.Explicit(
                            listOf(
                                ExplicitPeriod(LocalDate.of(2027, 1, 1), LocalDate.of(2027, 1, 31)),
                                ExplicitPeriod(LocalDate.of(2027, 2, 2), LocalDate.of(2027, 2, 28)),
                            ),
                        ),
                    ),
                )
            }
        }

        assertEquals(
            null,
            transactions.execute { store.findYearByCode(organisationId, "FY2027") },
        )
    }

    @Test
    fun `a year that ends before it starts is refused`() {
        val organisationId = organisation("bounds")

        val failure =
            assertFailsWith<ApplicationException> {
                withRequestContext {
                    calendar.createYear(
                        CreateFiscalYearCommand(
                            organisationId,
                            ACTOR_ID,
                            "FY2027",
                            "Financial year 2027",
                            LocalDate.of(2027, 12, 31),
                            LocalDate.of(2027, 1, 1),
                        ),
                    )
                }
            }

        assertEquals("accounting.fiscal_calendar_bounds_invalid", failure.code)
    }

    @Test
    fun `a year created empty spans one to 371 days (COA-17)`() {
        val organisationId = organisation("year-length")
        val start = LocalDate.of(2027, 1, 1)

        fun create(
            code: String,
            end: LocalDate,
        ) = withRequestContext {
            calendar.createYear(
                CreateFiscalYearCommand(organisationId, ACTOR_ID, code, "Year $code", start, end),
            )
        }

        val refused =
            assertFailsWith<ApplicationException> { create("FY-LONG", start.plusDays(371)) }
        assertEquals("accounting.fiscal_year_too_long", refused.code)
        assertEquals(null, transactions.execute { store.findYearByCode(organisationId, "FY-LONG") })

        create("FY-53W", start.plusDays(370))
        val stub = LocalDate.of(2028, 6, 1)
        withRequestContext {
            calendar.createYear(
                CreateFiscalYearCommand(organisationId, ACTOR_ID, "FY-STUB", "Stub", stub, stub),
            )
        }
    }

    @Test
    fun `every creation writes one audit row of dates, counts and lengths, never its text`() {
        // #394: the lifecycle transitions were audited and the creations were not. Each now writes
        // one MEDIUM row through AccountingAuditCommands, in the creation's own transaction.
        val organisationId = organisation("audit")
        val planned =
            withRequestContext {
                calendar.materialiseYear(
                    months(organisationId, 2027, code = "FY-AUDIT-PLANNED")
                        .copy(name = "Planned year of Wanjiru"),
                )
            }
        val (emptyYear, added) = emptyYearWithOneAddedPeriod(organisationId)

        val materialised = auditRow(organisationId, "fiscal_year.materialise")
        assertEquals(planned.fiscalYearId, materialised.entityId)
        assertEquals("FISCAL_YEAR", materialised.entityType)
        assertEquals("MEDIUM", materialised.severity)
        assertEquals("2027-01-01", materialised.metadata["startDate"].asText())
        assertEquals("2027-12-31", materialised.metadata["endDate"].asText())
        assertEquals(12, materialised.metadata["periodCount"].asInt())
        assertEquals("CALENDAR_MONTHS", materialised.metadata["layout"].asText())
        assertEquals(23, materialised.metadata["nameLength"].asInt())

        val created = auditRow(organisationId, "fiscal_year.create")
        assertEquals(emptyYear, created.entityId)
        assertEquals("2028-01-01", created.metadata["startDate"].asText())
        assertEquals("2028-12-31", created.metadata["endDate"].asText())
        assertEquals(
            setOf("startDate", "endDate", "nameLength"),
            created.metadata
                .fieldNames()
                .asSequence()
                .toSet(),
        )

        val period = auditRow(organisationId, "fiscal_period.add")
        assertEquals(added.key.fiscalPeriodId, period.entityId)
        assertEquals("FISCAL_PERIOD", period.entityType)
        assertEquals(emptyYear.toString(), period.metadata["fiscalYearId"].asText())
        assertEquals(1, period.metadata["periodNumber"].asInt())
        assertEquals("2028-01-31", period.metadata["endDate"].asText())

        AccountingAuditScan.assertCarriesNoFreeText(
            dsl,
            organisationId,
            "Wanjiru",
            "Kamau",
            "Plot 77",
            "FY-AUDIT",
        )
    }

    /** An empty 2028 year created by hand, then one period added to it (#394's audit test). */
    private fun emptyYearWithOneAddedPeriod(
        organisationId: UUID,
    ): Pair<UUID, FiscalPeriodSnapshot> {
        val emptyYear =
            withRequestContext {
                calendar.createYear(
                    CreateFiscalYearCommand(
                        organisationId,
                        ACTOR_ID,
                        "FY-AUDIT-EMPTY",
                        "Empty year of Kamau",
                        LocalDate.of(2028, 1, 1),
                        LocalDate.of(2028, 12, 31),
                    ),
                )
            }
        val added =
            withRequestContext {
                calendar.addPeriod(
                    AddFiscalPeriodCommand(
                        organisationId,
                        ACTOR_ID,
                        emptyYear,
                        "Plot 77 month",
                        LocalDate.of(2028, 1, 1),
                        LocalDate.of(2028, 1, 31),
                    ),
                )
            }
        return emptyYear to added
    }

    @Test
    fun `a refused creation writes no audit row`() {
        val organisationId = organisation("audit-refused")
        assertFailsWith<ApplicationException> {
            withRequestContext {
                calendar.createYear(
                    CreateFiscalYearCommand(
                        organisationId,
                        ACTOR_ID,
                        "FY-REFUSED",
                        "Refused",
                        LocalDate.of(2027, 1, 1),
                        LocalDate.of(2028, 1, 7),
                    ),
                )
            }
        }

        assertEquals(
            0,
            dsl.fetchCount(AUDIT_EVENT, auditOf(organisationId, "fiscal_year.create")),
        )
    }

    @Test
    fun `creating a calendar is permission gated`() {
        val organisationId = organisation("permission")

        assertFailsWith<ForbiddenOperationException> {
            withRequestContext {
                calendar.materialiseYear(months(organisationId, 2027).copy(actorId = STRANGER))
            }
        }
    }

    private fun emptyYear(organisationId: UUID): UUID =
        withRequestContext {
            calendar.createYear(
                CreateFiscalYearCommand(
                    organisationId,
                    ACTOR_ID,
                    "FY2027",
                    "Financial year 2027",
                    LocalDate.of(2027, 1, 1),
                    LocalDate.of(2027, 12, 31),
                ),
            )
        }

    private fun add(
        organisationId: UUID,
        yearId: UUID,
        number: Int,
        end: LocalDate,
    ): AddFiscalPeriodCommand {
        val start = YearMonth.of(end.year, number).atDay(1)
        return AddFiscalPeriodCommand(
            organisationId,
            ACTOR_ID,
            yearId,
            "Period $number",
            start,
            end,
        )
    }

    private fun auditOf(
        organisationId: UUID,
        action: String,
    ) = AUDIT_EVENT.ORGANISATION_ID.eq(organisationId).and(AUDIT_EVENT.ACTION.eq(action))

    /** The one row of [action] in the tenant. */
    private fun auditRow(
        organisationId: UUID,
        action: String,
    ): AuditRow =
        dsl
            .select(
                AUDIT_EVENT.ENTITY_ID,
                AUDIT_EVENT.ENTITY_TYPE,
                AUDIT_EVENT.SEVERITY,
                AUDIT_EVENT.METADATA_JSONB,
            ).from(AUDIT_EVENT)
            .where(auditOf(organisationId, action))
            .fetch { record ->
                AuditRow(
                    entityId = requireNotNull(record.get(AUDIT_EVENT.ENTITY_ID)),
                    entityType = requireNotNull(record.get(AUDIT_EVENT.ENTITY_TYPE)),
                    severity = requireNotNull(record.get(AUDIT_EVENT.SEVERITY)),
                    metadata =
                        MAPPER.readTree(
                            assertNotNull<JSONB>(record.get(AUDIT_EVENT.METADATA_JSONB)).data(),
                        ),
                )
            }.single()

    private data class AuditRow(
        val entityId: UUID,
        val entityType: String,
        val severity: String,
        val metadata: JsonNode,
    )

    private fun organisation(label: String): UUID =
        tenants.createActiveOrganisation("calendar-$label", ACTOR_ID)

    private fun months(
        organisationId: UUID,
        year: Int,
        startMonth: Month = Month.JANUARY,
        code: String = "FY2027",
    ) = MaterialiseFiscalYearCommand(
        organisationId = organisationId,
        actorId = ACTOR_ID,
        code = code,
        name = "Financial year $code",
        layout = FiscalYearLayout.CalendarMonths(year, startMonth),
    )

    private companion object {
        val ACTOR_ID: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
        val STRANGER: UUID = UUID.fromString("33333333-3333-3333-3333-333333333333")

        val MAPPER = ObjectMapper()
    }
}
