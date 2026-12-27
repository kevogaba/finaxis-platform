package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.application.HistoryPage
import com.finaxis.platform.accounting.application.RecordActorQueryService
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.rates.ExchangeRateDecisionCommand
import com.finaxis.platform.accounting.application.rates.ExchangeRateService
import com.finaxis.platform.accounting.application.rates.ExchangeRateSnapshot
import com.finaxis.platform.accounting.application.rates.ExchangeRateToleranceDecisionCommand
import com.finaxis.platform.accounting.application.rates.ExchangeRateToleranceService
import com.finaxis.platform.accounting.application.rates.ExchangeRateToleranceSnapshot
import com.finaxis.platform.accounting.application.rates.ListExchangeRateTolerancesQuery
import com.finaxis.platform.accounting.application.rates.ListExchangeRatesQuery
import com.finaxis.platform.accounting.application.rates.ProposeExchangeRateToleranceCommand
import com.finaxis.platform.accounting.application.rates.ProposeExchangeRatesCommand
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.ExchangeRateStatus
import com.finaxis.platform.accounting.domain.ExchangeRateToleranceStatus
import com.finaxis.platform.accounting.domain.ExchangeRateType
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
import kotlin.test.assertNull

/**
 * The reference exchange-rate and tolerance routes against mocked services (#444, ADR 0054): the
 * wire shape, that commands are built from the ambient caller only, the coarse authority gate and
 * request validation. The services' rules are theirs; the whole stack is
 * [com.finaxis.platform.accounting.ExchangeRateApiIntegrationTests].
 */
@WebMvcTest(
    controllers = [ExchangeRateController::class, ExchangeRateToleranceController::class],
    useDefaultFilters = false,
)
@AutoConfigureMockMvc
@Import(
    WebJsonConfiguration::class,
    ApiJsonCodec::class,
    ApiProblemFactory::class,
    ApiExceptionHandler::class,
    ApiVersioningConfiguration::class,
    AccountingWebTestConfiguration::class,
    ExchangeRateController::class,
    ExchangeRateToleranceController::class,
)
@MockitoBean(types = [RecordActorQueryService::class])
@Suppress("TooManyFunctions", "LargeClass")
class ExchangeRateControllerTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
    ) {
        @MockitoBean
        private lateinit var contexts: AccountingContextLookup

        @MockitoBean
        private lateinit var rates: ExchangeRateService

        @MockitoBean
        private lateinit var tolerances: ExchangeRateToleranceService

        private val organisationId = uuidV7()
        private val actorId = uuidV7()
        private val rateId = uuidV7()

        @BeforeEach
        fun installContext() {
            doReturn(AccountingContext(organisationId, null, actorId)).whenever(contexts).require()
        }

        @Test
        fun `a batch is proposed for the caller and answers 201 with plain decimal strings`() {
            doReturn(listOf(rate(ExchangeRateStatus.PENDING))).whenever(rates).propose(any())

            propose(
                """{"rates":[{"currency_code":"USD","rate_type":"DAILY",""" +
                    """"rate_date":"31-08-2026","rate":"129.5"}]}""",
            ).andExpect {
                status { isCreated() }
                jsonPath("$.items[0].id") { value(rateId.toString()) }
                jsonPath("$.items[0].currency_code") { value("USD") }
                jsonPath("$.items[0].rate_date") { value("31-08-2026") }
                jsonPath("$.items[0].rate") { value("129.5000000000") }
                jsonPath("$.items[0].status") { value("PENDING") }
                jsonPath("$.items[0].proposed_by") { value(actorId.toString()) }
            }

            val command = argumentCaptor<ProposeExchangeRatesCommand>()
            verify(rates).propose(command.capture())
            assertEquals(organisationId, command.firstValue.organisationId)
            assertEquals(actorId, command.firstValue.actorId)
            val sent = command.firstValue.rates.single()
            assertEquals(ExchangeRateType.DAILY, sent.rateType)
            assertEquals(LocalDate.of(2026, 8, 31), sent.rateDate)
            assertEquals(0, BigDecimal("129.5").compareTo(sent.rate))
        }

        @Test
        fun `a malformed proposal is a 400 and never reaches the service`() {
            fun batch(vararg items: String) = """{"rates":[${items.joinToString(",")}]}"""

            listOf(
                """{}""",
                batch(),
                batch(item(rate = "0")),
                batch(item(rate = "1e3")),
                batch(item(rate = "12345678901")),
                batch(item(rate = "1.12345678901")),
                batch(item(currency = "usd")),
                batch(item(date = "2026-08-31")),
                batch(item(type = "WEEKLY")),
                batch(item(currency = null)),
                batch(*Array(101) { item() }),
            ).forEach { body ->
                propose(body).andExpect { status { isBadRequest() } }
            }
            verify(rates, never()).propose(any())
        }

        private fun item(
            currency: String? = "USD",
            type: String = "DAILY",
            date: String = "31-08-2026",
            rate: String = "1",
        ): String {
            val currencyField = currency?.let { """"currency_code":"$it",""" }.orEmpty()
            return "{$currencyField\"rate_type\":\"$type\",\"rate_date\":\"$date\"," +
                "\"rate\":\"$rate\"}"
        }

        @Test
        fun `a body naming an id, an actor or an organisation is refused, not obeyed`() {
            val withId = item().replace("{", """{"id":"${uuidV7()}",""")
            listOf(
                """{"actor_id":"${uuidV7()}","rates":[${item()}]}""",
                """{"organisation_id":"${uuidV7()}","rates":[${item()}]}""",
                """{"rates":[$withId]}""",
            ).forEach { body -> propose(body).andExpect { status { isBadRequest() } } }

            verify(rates, never()).propose(any())
        }

        @Test
        fun `approve, reject and withdraw act as the caller on the rate in the path`() {
            doReturn(rate(ExchangeRateStatus.APPROVED)).whenever(rates).approve(any())
            doReturn(rate(ExchangeRateStatus.REJECTED)).whenever(rates).reject(any())
            doReturn(rate(ExchangeRateStatus.WITHDRAWN)).whenever(rates).withdraw(any())

            act("approve", null, "exchange_rate.approve").andExpect {
                status { isOk() }
                jsonPath("$.status") { value("APPROVED") }
            }
            act("reject", """{"reason":"Wrong fixing"}""", "exchange_rate.approve").andExpect {
                status { isOk() }
                jsonPath("$.status") { value("REJECTED") }
            }
            act("withdraw", null, "exchange_rate.propose").andExpect {
                status { isOk() }
                jsonPath("$.status") { value("WITHDRAWN") }
            }

            val approve = argumentCaptor<ExchangeRateDecisionCommand>()
            verify(rates).approve(approve.capture())
            assertEquals(
                ExchangeRateDecisionCommand(organisationId, rateId, actorId, null),
                approve.firstValue,
            )
            val reject = argumentCaptor<ExchangeRateDecisionCommand>()
            verify(rates).reject(reject.capture())
            assertEquals("Wrong fixing", reject.firstValue.reason)
            assertEquals(actorId, reject.firstValue.actorId)
        }

        @Test
        fun `a rejection with no body reaches the service with no reason`() {
            doReturn(rate(ExchangeRateStatus.REJECTED)).whenever(rates).reject(any())

            act("reject", null, "exchange_rate.approve").andExpect { status { isOk() } }

            val reject = argumentCaptor<ExchangeRateDecisionCommand>()
            verify(rates).reject(reject.capture())
            assertNull(reject.firstValue.reason)
        }

        @Test
        fun `each mutation is gated by its own coarse authority`() {
            act("approve", null, "exchange_rate.propose").andExpect { status { isForbidden() } }
            act("reject", "{}", "exchange_rate.propose").andExpect { status { isForbidden() } }
            act("withdraw", null, "exchange_rate.approve").andExpect { status { isForbidden() } }
            propose("""{"rates":[${item()}]}""", "exchange_rate.view").andExpect {
                status { isForbidden() }
            }
            verify(rates, never()).propose(any())
            verify(rates, never()).approve(any())
            verify(rates, never()).reject(any())
            verify(rates, never()).withdraw(any())
        }

        @Test
        fun `the list is an offset page with its filters parsed`() {
            doReturn(HistoryPage(listOf(rate(ExchangeRateStatus.APPROVED)), 1, 10, 11L))
                .whenever(rates)
                .list(any())

            mockMvc
                .get(ApiPaths.ACCOUNTING_EXCHANGE_RATES) {
                    param("currency_code", "USD")
                    param("rate_type", "CLOSING")
                    param("status", "APPROVED")
                    param("from", "01-08-2026")
                    param("to", "31-08-2026")
                    param("page", "1")
                    param("size", "10")
                    with(authentication(token("exchange_rate.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.items[0].status") { value("APPROVED") }
                    jsonPath("$.page.number") { value(1) }
                    jsonPath("$.page.size") { value(10) }
                    jsonPath("$.page.total_items") { value(11) }
                    jsonPath("$.page.has_previous") { value(true) }
                }

            val query = argumentCaptor<ListExchangeRatesQuery>()
            verify(rates).list(query.capture())
            assertEquals(organisationId, query.firstValue.organisationId)
            assertEquals(actorId, query.firstValue.actorId)
            assertEquals("USD", query.firstValue.filter.currencyCode)
            assertEquals(ExchangeRateType.CLOSING, query.firstValue.filter.rateType)
            assertEquals(ExchangeRateStatus.APPROVED, query.firstValue.filter.status)
            assertEquals(LocalDate.of(2026, 8, 1), query.firstValue.filter.rateDateFrom)
            assertEquals(LocalDate.of(2026, 8, 31), query.firstValue.filter.rateDateTo)
            assertEquals(1, query.firstValue.page)
            assertEquals(10, query.firstValue.pageSize)
        }

        @Test
        fun `a malformed filter is a 400 and never reaches the service`() {
            listOf(
                "currency_code" to "usd",
                "rate_type" to "WEEKLY",
                "status" to "DONE",
                "from" to "2026-08-01",
                "to" to "31/08/2026",
            ).forEach { (name, value) ->
                mockMvc
                    .get(ApiPaths.ACCOUNTING_EXCHANGE_RATES) {
                        param(name, value)
                        with(authentication(token("exchange_rate.view")))
                    }.andExpect { status { isBadRequest() } }
            }
            verify(rates, never()).list(any())
        }

        @Test
        fun `a rate is read by id and a read needs exchange_rate view`() {
            doReturn(rate(ExchangeRateStatus.PENDING))
                .whenever(rates)
                .get(organisationId, rateId, actorId)

            mockMvc
                .get("${ApiPaths.ACCOUNTING_EXCHANGE_RATES}/$rateId") {
                    with(authentication(token("exchange_rate.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.id") { value(rateId.toString()) }
                }
            mockMvc
                .get("${ApiPaths.ACCOUNTING_EXCHANGE_RATES}/$rateId") {
                    with(authentication(token("exchange_rate.propose")))
                }.andExpect { status { isForbidden() } }
            mockMvc
                .get("${ApiPaths.ACCOUNTING_EXCHANGE_RATES}/not-a-uuid") {
                    with(authentication(token("exchange_rate.view")))
                }.andExpect { status { isBadRequest() } }
        }

        @Test
        fun `a tolerance is proposed for the caller and the band is on the response only`() {
            doReturn(tolerance(ExchangeRateToleranceStatus.PENDING))
                .whenever(tolerances)
                .propose(any())

            toleranceCall(
                "",
                """{"currency_code":"USD","band_bps":250,"max_rate_age_days":3}""",
                "exchange_rate_tolerance.propose",
            ).andExpect {
                status { isCreated() }
                header {
                    string(
                        "Location",
                        "${ApiPaths.ACCOUNTING_EXCHANGE_RATE_TOLERANCES}/$rateId",
                    )
                }
                jsonPath("$.currency_code") { value("USD") }
                jsonPath("$.band_bps") { value(250) }
                jsonPath("$.max_rate_age_days") { value(3) }
                jsonPath("$.status") { value("PENDING") }
            }

            val command = argumentCaptor<ProposeExchangeRateToleranceCommand>()
            verify(tolerances).propose(command.capture())
            assertEquals(
                ProposeExchangeRateToleranceCommand(organisationId, actorId, "USD", 250, 3),
                command.firstValue,
            )
        }

        @Test
        fun `a tolerance with no currency is the tenant default and an age defaults to zero`() {
            doReturn(tolerance(ExchangeRateToleranceStatus.PENDING, currency = null))
                .whenever(tolerances)
                .propose(any())

            toleranceCall("", """{"band_bps":100}""", "exchange_rate_tolerance.propose")
                .andExpect {
                    status { isCreated() }
                    jsonPath("$.currency_code") { value(null) }
                }

            val command = argumentCaptor<ProposeExchangeRateToleranceCommand>()
            verify(tolerances).propose(command.capture())
            assertNull(command.firstValue.currencyCode)
            assertEquals(0, command.firstValue.maxRateAgeDays)
        }

        @Test
        fun `a malformed tolerance is a 400 and never reaches the service`() {
            listOf(
                """{}""",
                """{"currency_code":"usd","band_bps":1}""",
                """{"band_bps":"many"}""",
            ).forEach { body ->
                toleranceCall("", body, "exchange_rate_tolerance.propose")
                    .andExpect { status { isBadRequest() } }
            }
            verify(tolerances, never()).propose(any())
        }

        @Test
        fun `tolerance decisions act as the caller and each has its own coarse authority`() {
            doReturn(
                tolerance(ExchangeRateToleranceStatus.APPROVED),
            ).whenever(tolerances).approve(any())
            doReturn(
                tolerance(ExchangeRateToleranceStatus.REJECTED),
            ).whenever(tolerances).reject(any())
            doReturn(tolerance(ExchangeRateToleranceStatus.WITHDRAWN))
                .whenever(tolerances)
                .withdraw(any())
            doReturn(
                tolerance(ExchangeRateToleranceStatus.RETIRED),
            ).whenever(tolerances).retire(any())
            val approve = "exchange_rate_tolerance.approve"
            val propose = "exchange_rate_tolerance.propose"

            toleranceCall("/$rateId/approve", null, approve).andExpect { status { isOk() } }
            toleranceCall("/$rateId/reject", """{"reason":"No"}""", approve)
                .andExpect { status { isOk() } }
            toleranceCall("/$rateId/withdraw", null, propose).andExpect { status { isOk() } }
            toleranceCall("/$rateId/retire", """{"reason":"Unused"}""", approve).andExpect {
                status { isOk() }
                jsonPath("$.status") { value("RETIRED") }
            }
            toleranceCall("/$rateId/approve", null, propose).andExpect { status { isForbidden() } }
            toleranceCall("/$rateId/retire", null, propose).andExpect { status { isForbidden() } }
            toleranceCall("/$rateId/withdraw", null, approve).andExpect { status { isForbidden() } }

            val retire = argumentCaptor<ExchangeRateToleranceDecisionCommand>()
            verify(tolerances).retire(retire.capture())
            assertEquals(
                ExchangeRateToleranceDecisionCommand(organisationId, rateId, actorId, "Unused"),
                retire.firstValue,
            )
            val reject = argumentCaptor<ExchangeRateToleranceDecisionCommand>()
            verify(tolerances).reject(reject.capture())
            assertEquals("No", reject.firstValue.reason)
        }

        @Test
        fun `the tolerance list is an offset page filtered by status and read by view`() {
            doReturn(
                HistoryPage(listOf(tolerance(ExchangeRateToleranceStatus.APPROVED)), 0, 25, 1L),
            ).whenever(tolerances).list(any())
            doReturn(tolerance(ExchangeRateToleranceStatus.APPROVED))
                .whenever(tolerances)
                .get(organisationId, rateId, actorId)

            mockMvc
                .get(ApiPaths.ACCOUNTING_EXCHANGE_RATE_TOLERANCES) {
                    param("status", "APPROVED")
                    with(authentication(token("exchange_rate.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.items[0].band_bps") { value(250) }
                    jsonPath("$.page.total_items") { value(1) }
                }
            mockMvc
                .get("${ApiPaths.ACCOUNTING_EXCHANGE_RATE_TOLERANCES}/$rateId") {
                    with(authentication(token("exchange_rate.view")))
                }.andExpect { status { isOk() } }
            mockMvc
                .get(ApiPaths.ACCOUNTING_EXCHANGE_RATE_TOLERANCES) {
                    param("status", "DONE")
                    with(authentication(token("exchange_rate.view")))
                }.andExpect { status { isBadRequest() } }
            mockMvc
                .get(ApiPaths.ACCOUNTING_EXCHANGE_RATE_TOLERANCES) {
                    with(authentication(token("exchange_rate_tolerance.approve")))
                }.andExpect { status { isForbidden() } }

            val query = argumentCaptor<ListExchangeRateTolerancesQuery>()
            verify(tolerances).list(query.capture())
            assertEquals(ExchangeRateToleranceStatus.APPROVED, query.firstValue.status)
            assertEquals(organisationId, query.firstValue.organisationId)
        }

        private fun propose(
            body: String,
            authority: String = "exchange_rate.propose",
        ): ResultActionsDsl = post(ApiPaths.ACCOUNTING_EXCHANGE_RATES, body, authority)

        private fun act(
            act: String,
            body: String?,
            authority: String,
        ): ResultActionsDsl =
            post("${ApiPaths.ACCOUNTING_EXCHANGE_RATES}/$rateId/$act", body, authority)

        private fun toleranceCall(
            suffix: String,
            body: String?,
            authority: String,
        ): ResultActionsDsl =
            post("${ApiPaths.ACCOUNTING_EXCHANGE_RATE_TOLERANCES}$suffix", body, authority)

        private fun post(
            path: String,
            body: String?,
            authority: String,
        ): ResultActionsDsl =
            mockMvc.post(path) {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                if (body != null) {
                    contentType = MediaType.APPLICATION_JSON
                    content = body
                }
                with(authentication(token(authority)))
            }

        private fun rate(status: ExchangeRateStatus) =
            ExchangeRateSnapshot(
                id = rateId,
                organisationId = organisationId,
                currencyCode = "USD",
                functionalCurrencyCode = "KES",
                rateType = ExchangeRateType.DAILY,
                rateDate = LocalDate.of(2026, 8, 31),
                functionalPerUnitRate = BigDecimal("129.5000000000"),
                source = "MANUAL",
                status = status,
                proposedBy = actorId,
                proposedAt = OffsetDateTime.parse("2026-08-31T10:00:00Z"),
                decidedBy = null,
                decidedAt = null,
                decisionReason = null,
                supersededByRateId = null,
                revokedBy = null,
                revokedAt = null,
                revocationReason = null,
                rowVersion = 0,
            )

        private fun tolerance(
            status: ExchangeRateToleranceStatus,
            currency: String? = "USD",
        ) = ExchangeRateToleranceSnapshot(
            id = rateId,
            organisationId = organisationId,
            currencyCode = currency,
            toleranceBps = 250,
            maxRateAgeDays = 3,
            status = status,
            proposedBy = actorId,
            proposedAt = OffsetDateTime.parse("2026-08-31T10:00:00Z"),
            decidedBy = null,
            decidedAt = null,
            decisionReason = null,
            retiredBy = null,
            retiredAt = null,
            retirementReason = null,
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
    }
