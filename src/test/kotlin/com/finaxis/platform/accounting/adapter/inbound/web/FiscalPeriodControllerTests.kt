package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.application.FiscalCalendarPage
import com.finaxis.platform.accounting.application.FiscalCalendarQueryService
import com.finaxis.platform.accounting.application.FiscalPeriodCloseDecisionCommand
import com.finaxis.platform.accounting.application.FiscalPeriodCloseEvidence
import com.finaxis.platform.accounting.application.FiscalPeriodCloseRequestService
import com.finaxis.platform.accounting.application.FiscalPeriodCloseRequestSnapshot
import com.finaxis.platform.accounting.application.FiscalPeriodCloseRequestStatus
import com.finaxis.platform.accounting.application.FiscalPeriodLifecycleService
import com.finaxis.platform.accounting.application.FiscalPeriodStateChangeCommand
import com.finaxis.platform.accounting.application.FiscalPeriodView
import com.finaxis.platform.accounting.application.HistoryPage
import com.finaxis.platform.accounting.application.ListFiscalPeriodCloseRequestsQuery
import com.finaxis.platform.accounting.application.ListFiscalPeriodsQuery
import com.finaxis.platform.accounting.application.RecordActorQueryService
import com.finaxis.platform.accounting.application.RequestFiscalPeriodCloseCommand
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.accounting.domain.FiscalPeriodSnapshot
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.common.application.ActorRef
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
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@WebMvcTest(controllers = [FiscalPeriodController::class], useDefaultFilters = false)
@AutoConfigureMockMvc
@Import(
    WebJsonConfiguration::class,
    ApiJsonCodec::class,
    ApiProblemFactory::class,
    ApiExceptionHandler::class,
    ApiVersioningConfiguration::class,
    AccountingWebTestConfiguration::class,
    FiscalPeriodController::class,
)
@Suppress("TooManyFunctions", "LargeClass")
class FiscalPeriodControllerTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
    ) {
        @MockitoBean
        private lateinit var actors: RecordActorQueryService

        @MockitoBean
        private lateinit var contexts: AccountingContextLookup

        @MockitoBean
        private lateinit var queries: FiscalCalendarQueryService

        @MockitoBean
        private lateinit var lifecycle: FiscalPeriodLifecycleService

        @MockitoBean
        private lateinit var closeRequests: FiscalPeriodCloseRequestService

        private val organisationId = uuidV7()
        private val actorId = uuidV7()
        private val periodId = uuidV7()
        private val key = FiscalPeriodKey(organisationId, periodId)

        @BeforeEach
        fun installContext() {
            doReturn(AccountingContext(organisationId, null, actorId)).whenever(contexts).require()
            doReturn(
                view(FiscalPeriodStatus.OPEN),
            ).whenever(queries).getPeriod(organisationId, periodId, actorId)
        }

        @Test
        fun `a period names who last closed it`() {
            doReturn(mapOf(periodId to ActorRef(actorId, "Asha M.", member = true)))
                .whenever(actors)
                .closersOf(organisationId, actorId, listOf(periodId))

            mockMvc
                .get("${ApiPaths.ACCOUNTING_FISCAL_PERIODS}/$periodId") {
                    with(authentication(token("fiscal_period.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.closed_by.id") { value(actorId.toString()) }
                    jsonPath("$.closed_by.display_name") { value("Asha M.") }
                }
        }

        @Test
        fun `the period list is an offset page filtered by year and status`() {
            val yearId = uuidV7()
            val view =
                FiscalPeriodView(
                    periodId,
                    yearId,
                    7,
                    "July 2027",
                    LocalDate.of(2027, 7, 1),
                    LocalDate.of(2027, 7, 31),
                    FiscalPeriodStatus.OPEN,
                )
            doReturn(FiscalCalendarPage(listOf(view), 0, 25, 1L))
                .whenever(queries)
                .listPeriods(any())

            mockMvc
                .get(ApiPaths.ACCOUNTING_FISCAL_PERIODS) {
                    param("fiscal_year_id", yearId.toString())
                    param("status", "OPEN")
                    with(authentication(token("fiscal_period.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.items[0].id") { value(periodId.toString()) }
                    jsonPath("$.items[0].fiscal_year_id") { value(yearId.toString()) }
                    jsonPath("$.items[0].number") { value(7) }
                    jsonPath("$.items[0].start_date") { value("01-07-2027") }
                    jsonPath("$.items[0].end_date") { value("31-07-2027") }
                    jsonPath("$.items[0].status") { value("OPEN") }
                    jsonPath("$.page.total_items") { value(1) }
                }

            val query = argumentCaptor<ListFiscalPeriodsQuery>()
            verify(queries).listPeriods(query.capture())
            assertEquals(yearId, query.firstValue.fiscalYearId)
            assertEquals(FiscalPeriodStatus.OPEN, query.firstValue.status)
            assertEquals(organisationId, query.firstValue.organisationId)
        }

        @Test
        fun `a bad status or year filter is a 400 invalid_parameter`() {
            listOf("status=SOFT_CLOSED", "fiscal_year_id=nope").forEach { query ->
                mockMvc
                    .get("${ApiPaths.ACCOUNTING_FISCAL_PERIODS}?$query") {
                        with(authentication(token("fiscal_period.view")))
                    }.andExpect {
                        status { isBadRequest() }
                        jsonPath("$.code") { value("invalid_parameter") }
                    }
            }
            verify(queries, never()).listPeriods(any())
        }

        @Test
        fun `a period reads as its state and close evidence carries decimal strings`() {
            doReturn(
                FiscalPeriodCloseEvidence(
                    LocalDate.of(2027, 7, 1),
                    LocalDate.of(2027, 7, 31),
                    LocalDate.of(2027, 8, 1),
                    BigDecimal("1000.500000"),
                    BigDecimal("1000.5"),
                    3,
                    false,
                ),
            ).whenever(queries).closeEvidence(key, actorId)

            mockMvc
                .get("${ApiPaths.ACCOUNTING_FISCAL_PERIODS}/$periodId") {
                    with(authentication(token("fiscal_period.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.id") { value(periodId.toString()) }
                    jsonPath("$.status") { value("OPEN") }
                }
            mockMvc
                .get("${ApiPaths.ACCOUNTING_FISCAL_PERIODS}/$periodId/close-evidence") {
                    with(authentication(token("fiscal_period.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.debit_total") { value("1000.500000") }
                    jsonPath("$.credit_total") { value("1000.5") }
                    jsonPath("$.accounts_moved") { value(3) }
                    jsonPath("$.business_date") { value("01-08-2027") }
                    jsonPath("$.period_end_overridden") { value(false) }
                }
        }

        @Test
        fun `a period that was never closed has no evidence`() {
            doReturn(null).whenever(queries).closeEvidence(key, actorId)

            mockMvc
                .get("${ApiPaths.ACCOUNTING_FISCAL_PERIODS}/$periodId/close-evidence") {
                    with(authentication(token("fiscal_period.view")))
                }.andExpect { status { isNoContent() } }
        }

        @Test
        fun `open, close, reopen and lock build the command from the caller and read back`() {
            doReturn(
                view(FiscalPeriodStatus.CLOSED),
            ).whenever(queries).getPeriod(organisationId, periodId, actorId)
            doReturn(snapshot(FiscalPeriodStatus.OPEN)).whenever(lifecycle).open(any())
            doReturn(snapshot(FiscalPeriodStatus.CLOSED)).whenever(lifecycle).close(any())
            doReturn(snapshot(FiscalPeriodStatus.OPEN)).whenever(lifecycle).reopen(any())
            doReturn(snapshot(FiscalPeriodStatus.LOCKED)).whenever(lifecycle).lock(any())

            act("open", null, "fiscal_period.open").andExpect {
                status { isOk() }
                jsonPath("$.status") { value("CLOSED") }
            }
            act("close", """{"reason":"Month end","close_before_period_end":true}""", CLOSE)
                .andExpect { status { isOk() } }
            act("reopen", """{"reason":"Correction"}""", "fiscal_period.reopen")
                .andExpect { status { isOk() } }
            act("lock", """{"reason":"Audit complete"}""", "fiscal_period.lock")
                .andExpect { status { isOk() } }

            val command = argumentCaptor<FiscalPeriodStateChangeCommand>()
            verify(lifecycle).open(command.capture())
            assertEquals(FiscalPeriodStateChangeCommand(key, actorId), command.firstValue)
            verify(lifecycle).close(command.capture())
            assertEquals(
                FiscalPeriodStateChangeCommand(key, actorId, "Month end", true),
                command.lastValue,
            )
            verify(lifecycle).reopen(command.capture())
            assertEquals(
                FiscalPeriodStateChangeCommand(key, actorId, "Correction"),
                command.lastValue,
            )
            verify(lifecycle).lock(command.capture())
            assertEquals(
                FiscalPeriodStateChangeCommand(key, actorId, "Audit complete"),
                command.lastValue,
            )
        }

        @Test
        fun `a close without a body reaches the service with no reason, which owns the refusal`() {
            doReturn(snapshot(FiscalPeriodStatus.CLOSED)).whenever(lifecycle).close(any())

            act("close", null, CLOSE).andExpect { status { isOk() } }

            val command = argumentCaptor<FiscalPeriodStateChangeCommand>()
            verify(lifecycle).close(command.capture())
            assertEquals(null, command.firstValue.reason)
            assertFalse(command.firstValue.closeBeforePeriodEnd)
        }

        @Test
        fun `each act needs its own authority`() {
            mapOf(
                "open" to CLOSE,
                "close" to "fiscal_period.reopen",
                "reopen" to CLOSE,
                "lock" to CLOSE,
                "close-requests" to "fiscal_period.open",
            ).forEach { (act, authority) ->
                act(act, """{"reason":"x"}""", authority).andExpect { status { isForbidden() } }
            }
            verify(lifecycle, never()).open(any())
            verify(lifecycle, never()).close(any())
            verify(lifecycle, never()).reopen(any())
            verify(lifecycle, never()).lock(any())
            verify(closeRequests, never()).request(any())
        }

        @Test
        fun `a close request is created, read back and listed`() {
            val request = closeRequest()
            doReturn(mapOf(actorId to ActorRef(actorId, "Asha M.", member = true)))
                .whenever(actors)
                .named(organisationId, actorId, "fiscal_period.view", listOf(actorId, null))
            doReturn(request).whenever(closeRequests).request(any())
            doReturn(request).whenever(closeRequests).get(organisationId, request.id, actorId)
            doReturn(HistoryPage(listOf(request), 0, 25, 1L))
                .whenever(closeRequests)
                .list(any())

            act("close-requests", """{"reason":"Month end"}""", CLOSE).andExpect {
                status { isCreated() }
                header {
                    string(
                        "Location",
                        "${ApiPaths.ACCOUNTING_FISCAL_PERIOD_CLOSE_REQUESTS}/${request.id}",
                    )
                }
                jsonPath("$.id") { value(request.id.toString()) }
                jsonPath("$.fiscal_period_id") { value(periodId.toString()) }
                jsonPath("$.status") { value("PENDING") }
                jsonPath("$.request_reason") { value("Month end") }
                jsonPath("$.requested_by") { value(actorId.toString()) }
                jsonPath("$.decided_by") { value(null) }
                jsonPath("$.people") { value(null) }
                jsonPath("$.close_before_period_end") { value(false) }
                jsonPath("$.row_version") { value(0) }
            }
            mockMvc
                .get("${ApiPaths.ACCOUNTING_FISCAL_PERIODS}/$periodId/close-requests") {
                    param("size", "10")
                    with(authentication(token("fiscal_period.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.items[0].id") { value(request.id.toString()) }
                    jsonPath("$.items[0].people.length()") { value(1) }
                    jsonPath("$.items[0].people[0].id") { value(actorId.toString()) }
                    jsonPath("$.items[0].people[0].display_name") { value("Asha M.") }
                    jsonPath("$.page.size") { value(25) }
                }

            val command = argumentCaptor<RequestFiscalPeriodCloseCommand>()
            verify(closeRequests).request(command.capture())
            assertEquals(
                RequestFiscalPeriodCloseCommand(key, actorId, "Month end", false),
                command.firstValue,
            )
            val query = argumentCaptor<ListFiscalPeriodCloseRequestsQuery>()
            verify(closeRequests).list(query.capture())
            assertEquals(ListFiscalPeriodCloseRequestsQuery(key, actorId, 0, 10), query.firstValue)
        }

        @Test
        fun `one request is read by its id, under the period's view`() {
            val requestId = uuidV7()
            val request = closeRequest(requestId, FiscalPeriodCloseRequestStatus.PENDING)
            doReturn(request).whenever(closeRequests).get(organisationId, requestId, actorId)
            val path = "${ApiPaths.ACCOUNTING_FISCAL_PERIOD_CLOSE_REQUESTS}/$requestId"

            mockMvc.get(path) { with(authentication(token("fiscal_period.view"))) }.andExpect {
                status { isOk() }
                jsonPath("$.id") { value(requestId.toString()) }
                jsonPath("$.fiscal_period_id") { value(periodId.toString()) }
            }
            mockMvc.get(path) { with(authentication(token(CLOSE))) }.andExpect {
                status { isForbidden() }
            }
        }

        @Test
        fun `approve, reject and withdraw decide the request as the caller`() {
            val requestId = uuidV7()
            val rejected = closeRequest(requestId, FiscalPeriodCloseRequestStatus.REJECTED)
            doReturn(snapshot(FiscalPeriodStatus.CLOSED))
                .whenever(lifecycle)
                .approveCloseRequest(any())
            doReturn(
                view(FiscalPeriodStatus.CLOSED),
            ).whenever(queries).getPeriod(organisationId, periodId, actorId)
            doReturn(rejected).whenever(closeRequests).reject(any())
            doReturn(rejected).whenever(closeRequests).withdraw(any())
            doReturn(rejected).whenever(closeRequests).get(organisationId, requestId, actorId)

            decide(requestId, "approve", null).andExpect {
                status { isOk() }
                jsonPath("$.status") { value("CLOSED") }
            }
            decide(requestId, "reject", """{"reason":"Not ready"}""").andExpect {
                status { isOk() }
                jsonPath("$.status") { value("REJECTED") }
            }
            decide(requestId, "withdraw", null).andExpect { status { isOk() } }

            val command = argumentCaptor<FiscalPeriodCloseDecisionCommand>()
            verify(lifecycle).approveCloseRequest(command.capture())
            assertEquals(
                FiscalPeriodCloseDecisionCommand(organisationId, requestId, actorId),
                command.firstValue,
            )
            verify(closeRequests).reject(command.capture())
            assertEquals("Not ready", command.lastValue.reason)
            verify(closeRequests).withdraw(command.capture())
            assertEquals(requestId, command.lastValue.requestId)
        }

        @Test
        fun `the PLATFORM organisation is refused on every kind of route`() {
            doReturn(AccountingContext(PlatformOrganisation.ID, null, actorId))
                .whenever(contexts)
                .require()

            act("close", """{"reason":"x"}""", CLOSE).andExpect {
                status { isForbidden() }
                jsonPath("$.code") { value("tenant_context_required") }
            }
            decide(uuidV7(), "approve", null).andExpect {
                status { isForbidden() }
                jsonPath("$.code") { value("tenant_context_required") }
            }
            mockMvc
                .get("${ApiPaths.ACCOUNTING_FISCAL_PERIODS}/$periodId") {
                    with(authentication(token("fiscal_period.view")))
                }.andExpect {
                    status { isForbidden() }
                    jsonPath("$.code") { value("tenant_context_required") }
                }
            verify(lifecycle, never()).close(any())
            verify(lifecycle, never()).approveCloseRequest(any())
        }

        @Test
        fun `an unknown property or a malformed id is a 400`() {
            act("close", """{"reason":"x","organisation_id":"${uuidV7()}"}""", CLOSE)
                .andExpect { status { isBadRequest() } }
            act(
                "reopen",
                """{"reason":"x","close_before_period_end":true}""",
                "fiscal_period.reopen",
            ).andExpect { status { isBadRequest() } }
            mockMvc
                .post("${ApiPaths.ACCOUNTING_FISCAL_PERIODS}/not-a-uuid/close") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType.APPLICATION_JSON
                    content = "{}"
                    with(authentication(token(CLOSE)))
                }.andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value("invalid_parameter") }
                }
            verify(lifecycle, never()).close(any())
            verify(lifecycle, never()).reopen(any())
        }

        private fun act(
            act: String,
            body: String?,
            authority: String,
        ): ResultActionsDsl =
            mockMvc.post("${ApiPaths.ACCOUNTING_FISCAL_PERIODS}/$periodId/$act") {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                if (body != null) {
                    contentType = MediaType.APPLICATION_JSON
                    content = body
                }
                with(authentication(token(authority)))
            }

        private fun decide(
            requestId: UUID,
            act: String,
            body: String?,
        ): ResultActionsDsl =
            mockMvc.post("${ApiPaths.ACCOUNTING_FISCAL_PERIOD_CLOSE_REQUESTS}/$requestId/$act") {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                if (body != null) {
                    contentType = MediaType.APPLICATION_JSON
                    content = body
                }
                with(authentication(token(CLOSE)))
            }

        private fun view(status: FiscalPeriodStatus) =
            FiscalPeriodView(
                periodId,
                uuidV7(),
                7,
                "July 2027",
                LocalDate.of(2027, 7, 1),
                LocalDate.of(2027, 7, 31),
                status,
            )

        private fun snapshot(status: FiscalPeriodStatus) =
            FiscalPeriodSnapshot(
                key,
                LocalDate.of(2027, 7, 1),
                LocalDate.of(2027, 7, 31),
                status,
            )

        private fun closeRequest(
            id: UUID = uuidV7(),
            status: FiscalPeriodCloseRequestStatus = FiscalPeriodCloseRequestStatus.PENDING,
        ) = FiscalPeriodCloseRequestSnapshot(
            id = id,
            period = key,
            status = status,
            closeBeforePeriodEnd = false,
            requestReason = "Month end",
            requestedBy = actorId,
            requestedAt = OffsetDateTime.parse("2027-08-01T10:00:00Z"),
            decidedBy = null,
            decidedAt = null,
            decisionReason = null,
            rowVersion = 0,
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

        private companion object {
            const val CLOSE = "fiscal_period.close"
        }
    }
