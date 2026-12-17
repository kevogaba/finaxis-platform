package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.application.AddFiscalPeriodCommand
import com.finaxis.platform.accounting.application.CreateFiscalYearCommand
import com.finaxis.platform.accounting.application.FiscalCalendarPage
import com.finaxis.platform.accounting.application.FiscalCalendarQueryService
import com.finaxis.platform.accounting.application.FiscalCalendarService
import com.finaxis.platform.accounting.application.FiscalPeriodView
import com.finaxis.platform.accounting.application.FiscalYearSummary
import com.finaxis.platform.accounting.application.ListFiscalYearsQuery
import com.finaxis.platform.accounting.application.MaterialiseFiscalYearCommand
import com.finaxis.platform.accounting.application.MaterialisedFiscalYear
import com.finaxis.platform.accounting.application.YearEndClosePreview
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.yearend.ClearingLine
import com.finaxis.platform.accounting.application.yearend.ScopeClosePlan
import com.finaxis.platform.accounting.application.yearend.YearEndClosePlan
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.ExplicitPeriod
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.accounting.domain.FiscalPeriodSnapshot
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.accounting.domain.FiscalYearLayout
import com.finaxis.platform.accounting.domain.FiscalYearStatus
import com.finaxis.platform.accounting.domain.WeekPatternKind
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiExceptionHandler
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.api.ApiProblemFactory
import com.finaxis.platform.common.web.api.WebJsonConfiguration
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.common.web.versioning.ApiVersioningConfiguration
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request
    .SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.math.BigDecimal
import java.time.LocalDate
import java.time.Month
import kotlin.test.assertEquals

@WebMvcTest(controllers = [FiscalCalendarController::class], useDefaultFilters = false)
@AutoConfigureMockMvc
@Import(
    WebJsonConfiguration::class,
    ApiJsonCodec::class,
    ApiProblemFactory::class,
    ApiExceptionHandler::class,
    ApiVersioningConfiguration::class,
    AccountingWebTestConfiguration::class,
    FiscalCalendarController::class,
)
@Suppress("TooManyFunctions")
class FiscalCalendarControllerTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
    ) {
        @MockitoBean
        private lateinit var contexts: AccountingContextLookup

        @MockitoBean
        private lateinit var calendar: FiscalCalendarService

        @MockitoBean
        private lateinit var queries: FiscalCalendarQueryService

        private val organisationId = uuidV7()
        private val actorId = uuidV7()
        private val yearId = uuidV7()

        @BeforeEach
        fun installContext() {
            doReturn(AccountingContext(organisationId, null, actorId)).whenever(contexts).require()
            doReturn(summary()).whenever(queries).getYear(organisationId, yearId, actorId)
        }

        @Test
        fun `the year list is an offset page with dd-MM-yyyy dates and a derived status`() {
            doReturn(FiscalCalendarPage(listOf(summary()), 1, 5, 11L))
                .whenever(queries)
                .listYears(any())

            mockMvc
                .get(ApiPaths.ACCOUNTING_FISCAL_YEARS) {
                    param("page", "1")
                    param("size", "5")
                    with(authentication(token("fiscal_period.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.items[0].id") { value(yearId.toString()) }
                    jsonPath("$.items[0].code") { value("FY2027") }
                    jsonPath("$.items[0].start_date") { value("01-01-2027") }
                    jsonPath("$.items[0].end_date") { value("31-12-2027") }
                    jsonPath("$.items[0].status.period_count") { value(0) }
                    jsonPath("$.items[0].status.fully_divided") { value(false) }
                    jsonPath("$.items[0].status.periods_by_status.OPEN") { value(0) }
                    jsonPath("$.page.number") { value(1) }
                    jsonPath("$.page.size") { value(5) }
                    jsonPath("$.page.total_items") { value(11) }
                    jsonPath("$.page.total_pages") { value(3) }
                }

            val query = argumentCaptor<ListFiscalYearsQuery>()
            verify(queries).listYears(query.capture())
            assertEquals(ListFiscalYearsQuery(organisationId, actorId, 1, 5), query.firstValue)
        }

        @Test
        fun `the close preview is read as the caller and shows each scope's net`() {
            val branch = uuidV7()
            doReturn(
                YearEndClosePreview(
                    fiscalYearId = yearId,
                    asOf = LocalDate.of(2027, 12, 31),
                    functionalCurrencyCode = "KES",
                    retainedEarningsDesignated = true,
                    plan =
                        YearEndClosePlan(
                            LocalDate.of(2027, 12, 31),
                            listOf(
                                ScopeClosePlan(
                                    branch,
                                    listOf(
                                        ClearingLine(uuidV7(), "4010", BigDecimal("-500")),
                                        ClearingLine(uuidV7(), "5010", BigDecimal("200")),
                                    ),
                                ),
                            ),
                        ),
                ),
            ).whenever(queries).yearEndClosePreview(organisationId, yearId, actorId)

            mockMvc
                .get("${ApiPaths.ACCOUNTING_FISCAL_YEARS}/$yearId/close-preview") {
                    with(authentication(token("fiscal_period.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.as_of") { value("31-12-2027") }
                    jsonPath("$.retained_earnings_designated") { value(true) }
                    jsonPath("$.scopes[0].branch_id") { value(branch.toString()) }
                    jsonPath("$.scopes[0].accounts_cleared") { value(2) }
                    jsonPath("$.scopes[0].net_earnings") { value("300") }
                    jsonPath("$.scopes[0].retained_earnings_side") { value("CREDIT") }
                }
        }

        @Test
        fun `a year is read as the caller`() {
            mockMvc
                .get("${ApiPaths.ACCOUNTING_FISCAL_YEARS}/$yearId") {
                    with(authentication(token("fiscal_period.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.name") { value("Financial year 2027") }
                }
        }

        @Test
        fun `calendar months materialise a year and answer 201 with its location`() {
            doReturn(MaterialisedFiscalYear(yearId, emptyList()))
                .whenever(calendar)
                .materialiseYear(any())

            createYear(
                """{"code":"FY2027","name":"Financial year 2027","layout":""" +
                    """{"kind":"CALENDAR_MONTHS","start_year":2027,"start_month":7}}""",
            ).andExpect {
                status { isCreated() }
                header { string("Location", "${ApiPaths.ACCOUNTING_FISCAL_YEARS}/$yearId") }
                jsonPath("$.id") { value(yearId.toString()) }
            }

            val command = argumentCaptor<MaterialiseFiscalYearCommand>()
            verify(calendar).materialiseYear(command.capture())
            assertEquals(
                MaterialiseFiscalYearCommand(
                    organisationId,
                    actorId,
                    "FY2027",
                    "Financial year 2027",
                    FiscalYearLayout.CalendarMonths(2027, Month.JULY),
                ),
                command.firstValue,
            )
        }

        @Test
        fun `week pattern and explicit layouts are mapped from dd-MM-yyyy dates`() {
            doReturn(MaterialisedFiscalYear(yearId, emptyList()))
                .whenever(calendar)
                .materialiseYear(any())

            createYear(
                """{"code":"R","name":"Retail","layout":{"kind":"WEEK_PATTERN",""" +
                    """"start_date":"04-01-2027","pattern":"FOUR_FOUR_FIVE",""" +
                    """"fifty_third_week":true}}""",
            ).andExpect { status { isCreated() } }
            createYear(
                """{"code":"E","name":"Short","layout":{"kind":"EXPLICIT","periods":[""" +
                    """{"start_date":"01-10-2027","end_date":"31-10-2027","name":"Oct"},""" +
                    """{"start_date":"01-11-2027","end_date":"30-11-2027"}]}}""",
            ).andExpect { status { isCreated() } }

            val command = argumentCaptor<MaterialiseFiscalYearCommand>()
            verify(calendar, org.mockito.kotlin.times(2)).materialiseYear(command.capture())
            assertEquals(
                FiscalYearLayout.WeekPattern(
                    LocalDate.of(2027, 1, 4),
                    WeekPatternKind.FOUR_FOUR_FIVE,
                    true,
                ),
                command.firstValue.layout,
            )
            assertEquals(
                FiscalYearLayout.Explicit(
                    listOf(
                        ExplicitPeriod(
                            LocalDate.of(2027, 10, 1),
                            LocalDate.of(2027, 10, 31),
                            "Oct",
                        ),
                        ExplicitPeriod(LocalDate.of(2027, 11, 1), LocalDate.of(2027, 11, 30), null),
                    ),
                ),
                command.secondValue.layout,
            )
        }

        @Test
        fun `an undivided year goes to createYear with its bounds`() {
            doReturn(yearId).whenever(calendar).createYear(any())

            createYear(
                """{"code":"FY2027","name":"Financial year 2027","layout":{"kind":"UNDIVIDED",""" +
                    """"start_date":"01-01-2027","end_date":"31-12-2027"}}""",
            ).andExpect { status { isCreated() } }

            val command = argumentCaptor<CreateFiscalYearCommand>()
            verify(calendar).createYear(command.capture())
            assertEquals(LocalDate.of(2027, 1, 1), command.firstValue.startDate)
            assertEquals(LocalDate.of(2027, 12, 31), command.firstValue.endDate)
            verify(calendar, never()).materialiseYear(any())
        }

        @Test
        fun `invalid layouts and bodies are 400s that never reach the service`() {
            val head = """"code":"FY","name":"Year","layout":"""
            val periods =
                (1..54).joinToString(",") {
                    """{"start_date":"01-01-2027","end_date":"02-01-2027"}"""
                }
            val bodies =
                mapOf(
                    """{$head{"kind":"CALENDAR_MONTHS","start_year":2027}}""" to
                        "validation_failed",
                    """{$head{"kind":"CALENDAR_MONTHS","start_year":2027,"start_month":13}}""" to
                        "validation_failed",
                    """{$head{"kind":"CALENDAR_MONTHS","start_year":1800,"start_month":1}}""" to
                        "validation_failed",
                    """{$head{"kind":"CALENDAR_MONTHS","start_year":2027,"start_month":1,""" +
                        """"start_date":"01-01-2027"}}""" to "validation_failed",
                    """{$head{"kind":"WEEK_PATTERN","start_date":"04-01-2027"}}""" to
                        "validation_failed",
                    """{$head{"kind":"EXPLICIT"}}""" to "validation_failed",
                    """{$head{"kind":"EXPLICIT","periods":[]}}""" to "validation_failed",
                    """{$head{"kind":"EXPLICIT","periods":[null]}}""" to "invalid_json",
                    """{$head{"kind":"EXPLICIT","periods":[$periods]}}""" to "validation_failed",
                    """{$head{"kind":"UNDIVIDED","start_date":"01-01-2027"}}""" to
                        "validation_failed",
                    """{$head{"start_year":2027}}""" to "validation_failed",
                    """{$head{"kind":"MONTHLY"}}""" to "invalid_json",
                    """{$head{"kind":"UNDIVIDED","start_date":"2027-01-01",""" +
                        """"end_date":"31-12-2027"}}""" to "invalid_json",
                    """{"code":"${"c".repeat(33)}","name":"Year","layout":""" +
                        """{"kind":"CALENDAR_MONTHS","start_year":2027,"start_month":1}}""" to
                        "validation_failed",
                    """{"code":"FY","name":"","layout":{"kind":"CALENDAR_MONTHS",""" +
                        """"start_year":2027,"start_month":1}}""" to "validation_failed",
                    """{"code":"FY","name":"Year"}""" to "validation_failed",
                    """{$head{"kind":"CALENDAR_MONTHS","start_year":2027,"start_month":1},""" +
                        """"organisation_id":"${uuidV7()}"}""" to "invalid_json",
                )
            bodies.forEach { (body, code) ->
                createYear(body).andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value(code) }
                }
            }
            verify(calendar, never()).materialiseYear(any())
            verify(calendar, never()).createYear(any())
        }

        @Test
        fun `a period is added to a year and read back as the caller`() {
            val key = FiscalPeriodKey(organisationId, uuidV7())
            val snapshot =
                FiscalPeriodSnapshot(
                    key,
                    LocalDate.of(2027, 1, 1),
                    LocalDate.of(2027, 1, 31),
                    FiscalPeriodStatus.FUTURE,
                )
            doReturn(snapshot).whenever(calendar).addPeriod(any())
            doReturn(
                FiscalPeriodView(
                    key.fiscalPeriodId,
                    yearId,
                    1,
                    "January",
                    snapshot.startDate,
                    snapshot.endDate,
                    snapshot.status,
                ),
            ).whenever(queries).getPeriod(organisationId, key.fiscalPeriodId, actorId)

            mockMvc
                .post("${ApiPaths.ACCOUNTING_FISCAL_YEARS}/$yearId/periods") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType.APPLICATION_JSON
                    content =
                        """{"name":"January","start_date":"01-01-2027","end_date":"31-01-2027"}"""
                    with(authentication(token("fiscal_period.open")))
                }.andExpect {
                    status { isCreated() }
                    header {
                        string(
                            "Location",
                            "${ApiPaths.ACCOUNTING_FISCAL_PERIODS}/${key.fiscalPeriodId}",
                        )
                    }
                    jsonPath("$.id") { value(key.fiscalPeriodId.toString()) }
                    jsonPath("$.start_date") { value("01-01-2027") }
                    jsonPath("$.end_date") { value("31-01-2027") }
                    jsonPath("$.status") { value("FUTURE") }
                    jsonPath("$.number") { value(1) }
                }

            val command = argumentCaptor<AddFiscalPeriodCommand>()
            verify(calendar).addPeriod(command.capture())
            assertEquals(yearId, command.firstValue.fiscalYearId)
            assertEquals(organisationId, command.firstValue.organisationId)
            assertEquals(actorId, command.firstValue.actorId)
        }

        @Test
        fun `the PLATFORM organisation is refused with tenant_context_required`() {
            doReturn(AccountingContext(PlatformOrganisation.ID, null, actorId))
                .whenever(contexts)
                .require()

            createYear(
                """{"code":"FY","name":"Year","layout":{"kind":"CALENDAR_MONTHS",""" +
                    """"start_year":2027,"start_month":1}}""",
            ).andExpect {
                status { isForbidden() }
                jsonPath("$.code") { value("tenant_context_required") }
            }
            mockMvc
                .get(ApiPaths.ACCOUNTING_FISCAL_YEARS) {
                    with(authentication(token("fiscal_period.view")))
                }.andExpect {
                    status { isForbidden() }
                    jsonPath("$.code") { value("tenant_context_required") }
                }
            verify(calendar, never()).materialiseYear(any())
        }

        @Test
        fun `a token without the route authority is refused before the service is asked`() {
            mockMvc
                .post(ApiPaths.ACCOUNTING_FISCAL_YEARS) {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType.APPLICATION_JSON
                    content =
                        """{"code":"FY","name":"Year","layout":{"kind":"CALENDAR_MONTHS",""" +
                        """"start_year":2027,"start_month":1}}"""
                    with(authentication(token("fiscal_period.view")))
                }.andExpect { status { isForbidden() } }
            mockMvc
                .get(ApiPaths.ACCOUNTING_FISCAL_YEARS) {
                    with(authentication(token("fiscal_period.open")))
                }.andExpect { status { isForbidden() } }
            verify(calendar, never()).materialiseYear(any())
            verify(queries, never()).listYears(any())
        }

        @Test
        fun `a malformed year id is a 400 invalid_parameter`() {
            mockMvc
                .get("${ApiPaths.ACCOUNTING_FISCAL_YEARS}/not-a-uuid") {
                    with(authentication(token("fiscal_period.view")))
                }.andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value("invalid_parameter") }
                }
        }

        private fun createYear(body: String): ResultActionsDsl =
            mockMvc.post(ApiPaths.ACCOUNTING_FISCAL_YEARS) {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                content = body
                with(authentication(token("fiscal_period.open")))
            }

        private fun summary() =
            FiscalYearSummary(
                id = yearId,
                code = "FY2027",
                name = "Financial year 2027",
                startDate = LocalDate.of(2027, 1, 1),
                endDate = LocalDate.of(2027, 12, 31),
                status =
                    FiscalYearStatus.derive(
                        LocalDate.of(2027, 1, 1),
                        LocalDate.of(2027, 12, 31),
                        emptyList(),
                    ),
            )

        private fun token(authority: String): AppPrincipalAuthenticationToken =
            AppPrincipalAuthenticationToken(
                AppPrincipal(
                    userId = actorId,
                    keycloakSubject = "user-$actorId",
                    organisationId = organisationId,
                    membershipId = uuidV7(),
                    email = "maker@acct.test",
                    fullName = "Maker",
                    permissions = setOf(authority),
                ),
            )
    }
