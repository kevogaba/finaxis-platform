package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.application.GlAccountName
import com.finaxis.platform.accounting.application.HistoryPage
import com.finaxis.platform.accounting.application.RecordActorQueryService
import com.finaxis.platform.accounting.application.RecordReferenceQueryService
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.revaluation.ClosingRate
import com.finaxis.platform.accounting.application.revaluation.FxRevaluationCommand
import com.finaxis.platform.accounting.application.revaluation.FxRevaluationLineRecord
import com.finaxis.platform.accounting.application.revaluation.FxRevaluationPreview
import com.finaxis.platform.accounting.application.revaluation.FxRevaluationRunDetail
import com.finaxis.platform.accounting.application.revaluation.FxRevaluationRunRecord
import com.finaxis.platform.accounting.application.revaluation.FxRevaluationRunResult
import com.finaxis.platform.accounting.application.revaluation.FxRevaluationService
import com.finaxis.platform.accounting.application.revaluation.GetFxRevaluationRunQuery
import com.finaxis.platform.accounting.application.revaluation.ListFxRevaluationRunsQuery
import com.finaxis.platform.accounting.application.revaluation.RevaluationLine
import com.finaxis.platform.accounting.application.revaluation.RevaluationPlan
import com.finaxis.platform.accounting.application.revaluation.RevaluationPosition
import com.finaxis.platform.accounting.domain.AccountingContext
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
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import kotlin.test.assertEquals

/**
 * The revaluation routes against a mocked service (#445, ADR 0055): the wire shape, that commands
 * are built from the ambient caller only, the coarse authority gate and request validation. The
 * service's rules are its own; the whole stack is
 * [com.finaxis.platform.accounting.FxRevaluationApiIntegrationTests].
 */
@WebMvcTest(controllers = [FxRevaluationController::class], useDefaultFilters = false)
@AutoConfigureMockMvc
@Import(
    WebJsonConfiguration::class,
    ApiJsonCodec::class,
    ApiProblemFactory::class,
    ApiExceptionHandler::class,
    ApiVersioningConfiguration::class,
    AccountingWebTestConfiguration::class,
    FxRevaluationController::class,
)
@MockitoBean(types = [RecordActorQueryService::class])
class FxRevaluationControllerTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
    ) {
        @MockitoBean
        private lateinit var references: RecordReferenceQueryService

        @MockitoBean
        private lateinit var contexts: AccountingContextLookup

        @MockitoBean
        private lateinit var revaluations: FxRevaluationService

        private val organisationId = uuidV7()
        private val actorId = uuidV7()
        private val periodId = uuidV7()
        private val runId = uuidV7()
        private val accountId = uuidV7()
        private val end = LocalDate.of(2026, 8, 31)

        @BeforeEach
        fun installContext() {
            doReturn(mapOf(accountId to GlAccountName("1020", "USD bank")))
                .whenever(references)
                .accounts(organisationId, actorId, "fx_revaluation.view", listOf(accountId))
            doReturn(AccountingContext(organisationId, null, actorId)).whenever(contexts).require()
        }

        @Test
        fun `a run is for the caller, answers 201 and needs fx_revaluation run`() {
            doReturn(FxRevaluationRunResult(run(), listOf(lineRecord())))
                .whenever(revaluations)
                .runInTransaction(any())

            runCall("""{"fiscal_period_id":"$periodId"}""", "fx_revaluation.run").andExpect {
                status { isCreated() }
                jsonPath("$.run.id") { value(runId.toString()) }
                jsonPath("$.run.revaluation_date") { value("31-08-2026") }
                jsonPath("$.run.journals_posted") { value(1) }
                jsonPath("$.lines[0].adjustment_functional") { value("200.00") }
                jsonPath("$.lines[0].closing_rate") { value("132.0000000000") }
                jsonPath("$.lines[0].account_code") { value("1020") }
                jsonPath("$.lines[0].account_name") { value("USD bank") }
                jsonPath("$.total_lines") { value(1) }
            }

            val command = argumentCaptor<FxRevaluationCommand>()
            verify(revaluations).runInTransaction(command.capture())
            assertEquals(
                FxRevaluationCommand(organisationId, actorId, periodId),
                command.firstValue,
            )
        }

        @Test
        fun `a run without the authority is 403 and a malformed one is 400`() {
            runCall("""{"fiscal_period_id":"$periodId"}""", "fx_revaluation.view")
                .andExpect { status { isForbidden() } }
            listOf("{}", """{"fiscal_period_id":"nope"}""", "").forEach {
                runCall(it, "fx_revaluation.run").andExpect { status { isBadRequest() } }
            }
            verify(revaluations, never()).runInTransaction(any())
        }

        @Test
        fun `a preview is a gated read with plain decimal strings and writes nothing`() {
            doReturn(preview()).whenever(revaluations).preview(any())

            mockMvc
                .get("${ApiPaths.ACCOUNTING_FX_REVALUATIONS}/preview") {
                    param("fiscal_period_id", periodId.toString())
                    with(authentication(token("fx_revaluation.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.revaluation_date") { value("31-08-2026") }
                    jsonPath("$.applicable") { value(true) }
                    jsonPath("$.lines_adjusted") { value(1) }
                    jsonPath("$.lines[0].target_functional") { value("13200.00") }
                    jsonPath("$.lines[0].account_code") { value("1020") }
                    jsonPath("$.lines[0].account_name") { value("USD bank") }
                }
            mockMvc
                .get("${ApiPaths.ACCOUNTING_FX_REVALUATIONS}/preview") {
                    param("fiscal_period_id", periodId.toString())
                    with(authentication(token("fx_revaluation.run")))
                }.andExpect { status { isForbidden() } }
            verify(revaluations).preview(FxRevaluationCommand(organisationId, actorId, periodId))
        }

        @Test
        fun `runs are listed a page at a time and one is read with a page of its lines`() {
            doReturn(HistoryPage(listOf(run()), 1, 10, 11L))
                .whenever(revaluations)
                .listRuns(any())
            doReturn(FxRevaluationRunDetail(run(), HistoryPage(listOf(lineRecord()), 0, 50, 1L)))
                .whenever(revaluations)
                .getRun(any())

            mockMvc
                .get(ApiPaths.ACCOUNTING_FX_REVALUATIONS) {
                    param("page", "1")
                    param("size", "10")
                    param("fiscal_period_id", periodId.toString())
                    with(authentication(token("fx_revaluation.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.items[0].lines_adjusted") { value(1) }
                    jsonPath("$.page.total_items") { value(11) }
                }
            mockMvc
                .get("${ApiPaths.ACCOUNTING_FX_REVALUATIONS}/$runId") {
                    with(authentication(token("fx_revaluation.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.run.id") { value(runId.toString()) }
                    jsonPath("$.lines[0].journal_entry_id") { exists() }
                    jsonPath("$.total_lines") { value(1) }
                }
            mockMvc
                .get(ApiPaths.ACCOUNTING_FX_REVALUATIONS) {
                    with(authentication(token("fx_revaluation.run")))
                }.andExpect { status { isForbidden() } }

            val list = argumentCaptor<ListFxRevaluationRunsQuery>()
            verify(revaluations).listRuns(list.capture())
            assertEquals(periodId, list.firstValue.fiscalPeriodId)
            assertEquals(1, list.firstValue.page)
            assertEquals(10, list.firstValue.pageSize)
            val detail = argumentCaptor<GetFxRevaluationRunQuery>()
            verify(revaluations).getRun(detail.capture())
            assertEquals(runId, detail.firstValue.runId)
            assertEquals(actorId, detail.firstValue.actorId)
        }

        private fun runCall(
            body: String,
            authority: String,
        ) = mockMvc.post(ApiPaths.ACCOUNTING_FX_REVALUATIONS) {
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
            contentType = MediaType.APPLICATION_JSON
            content = body
            with(authentication(token(authority)))
        }

        private fun run() =
            FxRevaluationRunRecord(
                id = runId,
                organisationId = organisationId,
                fiscalPeriodId = periodId,
                runNumber = 1,
                revaluationDate = end,
                functionalCurrencyCode = "KES",
                linesConsidered = 1,
                linesAdjusted = 1,
                journalsPosted = 1,
                createdAt = OffsetDateTime.parse("2026-09-01T10:00:00Z"),
                createdBy = actorId,
            )

        private fun lineRecord() =
            FxRevaluationLineRecord(
                id = uuidV7(),
                runId = runId,
                accountId = accountId,
                branchId = null,
                currencyCode = "USD",
                foreignBalance = BigDecimal("100.00"),
                functionalBalance = BigDecimal("13000.00"),
                closingRate = BigDecimal("132.0000000000"),
                exchangeRateId = uuidV7(),
                targetFunctional = BigDecimal("13200.00"),
                adjustmentFunctional = BigDecimal("200.00"),
                journalEntryId = uuidV7(),
            )

        private fun preview(): FxRevaluationPreview {
            val position =
                RevaluationPosition(
                    accountId,
                    "1020",
                    "USD",
                    null,
                    BigDecimal("100.00"),
                    BigDecimal("13000.00"),
                )
            val rate = ClosingRate(uuidV7(), "USD", end, BigDecimal("132.0000000000"))
            val line =
                RevaluationLine(position, rate, BigDecimal("13200.00"), BigDecimal("200.00"))
            return FxRevaluationPreview(
                periodId,
                end,
                "KES",
                RevaluationPlan(end, listOf(line), emptyList()),
            )
        }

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
