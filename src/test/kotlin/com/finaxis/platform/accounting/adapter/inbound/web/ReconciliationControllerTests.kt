package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.application.HistoryPage
import com.finaxis.platform.accounting.application.RecordActorQueryService
import com.finaxis.platform.accounting.application.balances.DailyBalanceRebuild
import com.finaxis.platform.accounting.application.balances.DailyBalanceRebuildHistoryService
import com.finaxis.platform.accounting.application.balances.ListDailyBalanceRebuildsQuery
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.reconciliation.ControlAccountReconciliationService
import com.finaxis.platform.accounting.application.reconciliation.ListReconciliationRunsQuery
import com.finaxis.platform.accounting.application.reconciliation.ReconciliationRun
import com.finaxis.platform.accounting.application.reconciliation.ReconciliationRunPage
import com.finaxis.platform.accounting.application.reconciliation.ReconciliationStatus
import com.finaxis.platform.accounting.application.reconciliation.ResolveReconciliationCommand
import com.finaxis.platform.accounting.application.reconciliation.RunReconciliationCommand
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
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
import org.mockito.kotlin.doThrow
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
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@WebMvcTest(
    controllers =
        [
            ControlAccountReconciliationController::class,
            ReconciliationRunController::class,
            DailyBalanceRebuildController::class,
        ],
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
    ControlAccountReconciliationController::class,
    ReconciliationRunController::class,
    DailyBalanceRebuildController::class,
)
@MockitoBean(types = [RecordActorQueryService::class])
@Suppress("TooManyFunctions")
class ReconciliationControllerTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
    ) {
        @MockitoBean
        private lateinit var contexts: AccountingContextLookup

        @MockitoBean
        private lateinit var reconciliation: ControlAccountReconciliationService

        @MockitoBean
        private lateinit var rebuilds: DailyBalanceRebuildHistoryService

        private val organisationId = uuidV7()
        private val actorId = uuidV7()
        private val accountId = uuidV7()
        private val context = AccountingContext(organisationId, null, actorId)

        @BeforeEach
        fun installContext() {
            doReturn(context).whenever(contexts).require()
        }

        @Test
        fun `a run is the caller's, with only an as-of date and an optional branch`() {
            val branch = uuidV7()
            doReturn(run(ReconciliationStatus.BREAK)).whenever(reconciliation).run(any())

            runRequest("""{"as_of_date":"31-01-2027","branch_id":"$branch"}""")
                .andExpect {
                    status { isCreated() }
                    jsonPath("$.status") { value("BREAK") }
                    jsonPath("$.account_id") { value(accountId.toString()) }
                    jsonPath("$.subledger_kind") { value("SAVINGS_DEPOSITS") }
                    jsonPath("$.as_of_date") { value("31-01-2027") }
                    jsonPath("$.gl_balance") { value("-1000.100000") }
                    jsonPath("$.subledger_balance") { value("-950.000000") }
                    jsonPath("$.difference") { value("50.100000") }
                    jsonPath("$.tolerance") { value("0.000000") }
                    jsonPath("$.tolerance_source") { value("EXACT") }
                    jsonPath("$.position_count") { value(2) }
                    jsonPath("$.gl_checkpoint_date") { value("30-01-2027") }
                    jsonPath("$.detail.newestPosition") { value("SAV-0002") }
                    jsonPath("$.detail.positionCount") { doesNotExist() }
                    jsonPath("$.detail.toleranceSource") { doesNotExist() }
                    jsonPath("$.resolved_by") { value(null) }
                }

            val command = argumentCaptor<RunReconciliationCommand>()
            verify(reconciliation).run(command.capture())
            assertEquals(
                RunReconciliationCommand(
                    organisationId,
                    actorId,
                    accountId,
                    LocalDate.of(2027, 1, 31),
                    branch,
                ),
                command.firstValue,
            )
        }

        @Test
        fun `a run body naming a tolerance, an identity or any unknown field is a 400`() {
            listOf(
                "tolerance",
                "tolerance_amount",
                "actor_id",
                "organisation_id",
                "requested_by",
                "run_by",
                "status",
            ).forEach { field ->
                runRequest("""{"as_of_date":"31-01-2027","$field":"1"}""")
                    .andExpect {
                        status { isBadRequest() }
                        jsonPath("$.code") { value("invalid_json") }
                    }
            }
            verify(reconciliation, never()).run(any())
        }

        @Test
        fun `a run needs a strict as-of date, and a malformed request never reaches the service`() {
            listOf(
                """{}""",
                """{"as_of_date":null}""",
                """{"as_of_date":"2027-01-31"}""",
                """{"as_of_date":"31-02-2027"}""",
                """{"as_of_date":"1-1-2027"}""",
                """{"as_of_date":"31-01-2027","branch_id":"nope"}""",
                """[]""",
                """not json""",
                "",
            ).forEach { body ->
                val status = runRequest(body).andReturn().response.status
                assertEquals(400, status, "body <$body>")
            }
            mockMvc
                .post("${ApiPaths.ACCOUNTING_CONTROL_ACCOUNTS}/not-a-uuid/reconciliation-runs") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"as_of_date":"31-01-2027"}"""
                    with(authentication(token("reconciliation.run")))
                }.andExpect { status { isBadRequest() } }
            verify(reconciliation, never()).run(any())
        }

        @Test
        fun `the services' own refusals keep their status and are never a 500`() {
            mapOf(
                ResourceNotFoundException("accounting.account_not_postable", "no") to 404,
                InvalidOperationException("accounting.not_a_control_account", "no") to 422,
                InvalidOperationException("accounting.reconciliation_date_in_future", "no") to 422,
                MissingPermissionException("reconciliation.run") to 403,
            ).forEach { (failure, expected) ->
                doThrow(failure).whenever(reconciliation).run(any())
                assertEquals(
                    expected,
                    runRequest("""{"as_of_date":"31-01-2027"}""").andReturn().response.status,
                )
            }
        }

        @Test
        fun `a run needs reconciliation run and a listing or history needs reconciliation view`() {
            runRequest("""{"as_of_date":"31-01-2027"}""", authority = "reconciliation.view")
                .andExpect { status { isForbidden() } }
            mockMvc
                .post("${ApiPaths.ACCOUNTING_RECONCILIATION_RUNS}/${uuidV7()}/resolve") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"reason":"x"}"""
                    with(authentication(token("reconciliation.run")))
                }.andExpect { status { isForbidden() } }
            mockMvc
                .get("${ApiPaths.ACCOUNTING_CONTROL_ACCOUNTS}/$accountId/reconciliation-runs") {
                    with(authentication(token("reconciliation.run")))
                }.andExpect { status { isForbidden() } }
            mockMvc
                .get(ApiPaths.ACCOUNTING_DAILY_BALANCE_REBUILDS) {
                    param("account_id", accountId.toString())
                    with(authentication(token("reconciliation.run")))
                }.andExpect { status { isForbidden() } }
            verify(reconciliation, never()).run(any())
            verify(reconciliation, never()).resolve(any())
            verify(reconciliation, never()).listRuns(any())
            verify(rebuilds, never()).list(any())
        }

        @Test
        fun `the listing passes the cursor it formats and reports the page size`() {
            val last = run(ReconciliationStatus.MATCHED)
            val after = uuidV7()
            doReturn(ReconciliationRunPage(listOf(last), last.id, 2))
                .whenever(reconciliation)
                .listRuns(any())

            mockMvc
                .get("${ApiPaths.ACCOUNTING_CONTROL_ACCOUNTS}/$accountId/reconciliation-runs") {
                    param("cursor", after.toString())
                    param("size", "2")
                    with(authentication(token("reconciliation.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.items[0].id") { value(last.id.toString()) }
                    jsonPath("$.next_cursor") { value(last.id.toString()) }
                    jsonPath("$.page_size") { value(2) }
                }

            val query = argumentCaptor<ListReconciliationRunsQuery>()
            verify(reconciliation).listRuns(query.capture())
            assertEquals(
                ListReconciliationRunsQuery(organisationId, actorId, accountId, 2, after),
                query.firstValue,
            )
        }

        @Test
        fun `the last page has no cursor, and the service owns the default size`() {
            doReturn(ReconciliationRunPage(emptyList(), null, 25))
                .whenever(reconciliation)
                .listRuns(any())

            mockMvc
                .get("${ApiPaths.ACCOUNTING_CONTROL_ACCOUNTS}/$accountId/reconciliation-runs") {
                    with(authentication(token("reconciliation.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.next_cursor") { value(null) }
                    jsonPath("$.page_size") { value(25) }
                }
            val query = argumentCaptor<ListReconciliationRunsQuery>()
            verify(reconciliation).listRuns(query.capture())
            assertNull(query.firstValue.cursor)
            assertNull(query.firstValue.pageSize)
        }

        @Test
        fun `a malformed cursor, size or path id is a 400 and reaches no service`() {
            val path = "${ApiPaths.ACCOUNTING_CONTROL_ACCOUNTS}/$accountId/reconciliation-runs"
            listOf(
                "cursor" to "nonsense",
                "cursor" to "1-1-1-1-1",
                "cursor" to "123",
                "size" to "x",
            ).forEach { (name, value) ->
                mockMvc
                    .get(path) {
                        param(name, value)
                        with(authentication(token("reconciliation.view")))
                    }.andExpect {
                        status { isBadRequest() }
                    }
            }
            mockMvc
                .get("${ApiPaths.ACCOUNTING_CONTROL_ACCOUNTS}/nope/reconciliation-runs") {
                    with(authentication(token("reconciliation.view")))
                }.andExpect { status { isBadRequest() } }
            verify(reconciliation, never()).listRuns(any())
        }

        @Test
        fun `an unknown account is the service's 404 on the listing`() {
            doThrow(ResourceNotFoundException("accounting.gl_account_not_found", "no"))
                .whenever(reconciliation)
                .listRuns(any())

            mockMvc
                .get("${ApiPaths.ACCOUNTING_CONTROL_ACCOUNTS}/$accountId/reconciliation-runs") {
                    with(authentication(token("reconciliation.view")))
                }.andExpect { status { isNotFound() } }
        }

        @Test
        fun `a resolve is the caller's, with only a reason from the body`() {
            val runId = uuidV7()
            doReturn(run(ReconciliationStatus.RESOLVED)).whenever(reconciliation).resolve(any())

            resolveRequest(runId, """{"reason":"Posted the missing deposit"}""")
                .andExpect {
                    status { isOk() }
                    jsonPath("$.status") { value("RESOLVED") }
                }

            val command = argumentCaptor<ResolveReconciliationCommand>()
            verify(reconciliation).resolve(command.capture())
            assertEquals(
                ResolveReconciliationCommand(
                    organisationId,
                    actorId,
                    runId,
                    "Posted the missing deposit",
                ),
                command.firstValue,
            )
        }

        @Test
        fun `a resolve without a body or reason reaches the service blank to be audited there`() {
            doThrow(InvalidOperationException("accounting.reconciliation_reason_required", "no"))
                .whenever(reconciliation)
                .resolve(any())

            assertEquals(422, resolveRequest(uuidV7(), null).andReturn().response.status)
            assertEquals(422, resolveRequest(uuidV7(), "{}").andReturn().response.status)

            val command = argumentCaptor<ResolveReconciliationCommand>()
            verify(reconciliation, org.mockito.kotlin.times(2)).resolve(command.capture())
            assertTrue(command.allValues.all { it.reason.isEmpty() })
        }

        @Test
        fun `a resolve body naming an identity or an unknown field is a 400`() {
            listOf("actor_id", "organisation_id", "resolved_by", "tolerance", "status").forEach {
                resolveRequest(uuidV7(), """{"reason":"x","$it":"1"}""")
                    .andExpect { status { isBadRequest() } }
            }
            resolveRequest(uuidV7(), "[]").andExpect { status { isBadRequest() } }
            mockMvc
                .post("${ApiPaths.ACCOUNTING_RECONCILIATION_RUNS}/not-a-uuid/resolve") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"reason":"x"}"""
                    with(authentication(token("reconciliation.resolve")))
                }.andExpect { status { isBadRequest() } }
            verify(reconciliation, never()).resolve(any())
        }

        @Test
        fun `the services' refusals of a resolve keep their status and are never a 500`() {
            mapOf(
                ResourceNotFoundException("accounting.reconciliation_run_not_found", "no") to 404,
                ForbiddenOperationException("accounting.reconciliation_self_resolution", "no") to
                    403,
                com.finaxis.platform.common.application.ConflictException(
                    "accounting.reconciliation_not_a_break",
                    "no",
                ) to 409,
            ).forEach { (failure, expected) ->
                doThrow(failure).whenever(reconciliation).resolve(any())
                assertEquals(
                    expected,
                    resolveRequest(uuidV7(), """{"reason":"x"}""").andReturn().response.status,
                )
            }
        }

        @Test
        fun `the rebuild history passes the account, page and size and answers an offset page`() {
            doReturn(HistoryPage(listOf(rebuild()), 1, 10, 11L)).whenever(rebuilds).list(any())

            mockMvc
                .get(ApiPaths.ACCOUNTING_DAILY_BALANCE_REBUILDS) {
                    param("account_id", accountId.toString())
                    param("page", "1")
                    param("size", "10")
                    with(authentication(token("reconciliation.view")))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.items[0].account_id") { value(accountId.toString()) }
                    jsonPath("$.items[0].reason") { value("Backfill repaired") }
                    jsonPath("$.items[0].from_date") { value("01-01-2027") }
                    jsonPath("$.items[0].series_rebuilt") { value(3) }
                    jsonPath("$.page.number") { value(1) }
                    jsonPath("$.page.total_items") { value(11) }
                }

            val query = argumentCaptor<ListDailyBalanceRebuildsQuery>()
            verify(rebuilds).list(query.capture())
            assertEquals(
                ListDailyBalanceRebuildsQuery(organisationId, accountId, actorId, 1, 10),
                query.firstValue,
            )
        }

        @Test
        fun `a history without a valid account, or with a bad page, is a 400`() {
            listOf(
                emptyMap(),
                mapOf("account_id" to "nope"),
                mapOf("account_id" to accountId.toString(), "page" to "x"),
                mapOf("account_id" to accountId.toString(), "size" to "x"),
            ).forEach { params ->
                mockMvc
                    .get(ApiPaths.ACCOUNTING_DAILY_BALANCE_REBUILDS) {
                        params.forEach { (name, value) -> param(name, value) }
                        with(authentication(token("reconciliation.view")))
                    }.andExpect { status { isBadRequest() } }
            }
            verify(rebuilds, never()).list(any())
        }

        private fun runRequest(
            body: String,
            authority: String = "reconciliation.run",
        ): ResultActionsDsl =
            mockMvc.post("${ApiPaths.ACCOUNTING_CONTROL_ACCOUNTS}/$accountId/reconciliation-runs") {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                content = body
                with(authentication(token(authority)))
            }

        private fun resolveRequest(
            runId: UUID,
            body: String?,
        ): ResultActionsDsl =
            mockMvc.post("${ApiPaths.ACCOUNTING_RECONCILIATION_RUNS}/$runId/resolve") {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                if (body != null) {
                    contentType = MediaType.APPLICATION_JSON
                    content = body
                }
                with(authentication(token("reconciliation.resolve")))
            }

        private fun token(authority: String) =
            AppPrincipalAuthenticationToken(
                AppPrincipal(
                    userId = actorId,
                    keycloakSubject = "user-$actorId",
                    organisationId = organisationId,
                    membershipId = uuidV7(),
                    email = "reader@acct.test",
                    fullName = "Reader",
                    permissions = setOf(authority),
                ),
            )

        private fun run(status: ReconciliationStatus) =
            ReconciliationRun(
                id = uuidV7(),
                organisationId = organisationId,
                accountId = accountId,
                branchId = null,
                kind = ControlSubledgerKind.SAVINGS_DEPOSITS,
                asOfDate = LocalDate.of(2027, 1, 31),
                currencyCode = "KES",
                glBalance = BigDecimal("-1000.100000"),
                subledgerBalance = BigDecimal("-950.000000"),
                difference = BigDecimal("50.100000"),
                tolerance = BigDecimal("0.000000"),
                status = status,
                provider = "savings-fake",
                detail =
                    mapOf(
                        "newestPosition" to "SAV-0002",
                        "positionCount" to 2,
                        "snapshotId" to "00000003-1",
                        "toleranceSource" to "EXACT",
                        "glCheckpointDate" to "2027-01-30",
                    ),
                resolutionReason = null,
                resolvedBy = null,
                resolvedAt = null,
                runBy = actorId,
                runAt = Instant.EPOCH,
            )

        private fun rebuild() =
            DailyBalanceRebuild(
                organisationId = organisationId,
                accountId = accountId,
                branchId = null,
                fromDate = LocalDate.of(2027, 1, 1),
                reason = "Backfill repaired",
                seriesRebuilt = 3,
                builtForBusinessDate = LocalDate.of(2027, 1, 31),
                actorId = actorId,
                rebuiltAt = Instant.EPOCH,
            )
    }
