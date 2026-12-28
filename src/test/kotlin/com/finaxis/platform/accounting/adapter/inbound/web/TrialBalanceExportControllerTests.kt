package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.reporting.TrialBalance
import com.finaxis.platform.accounting.application.reporting.TrialBalanceExportService
import com.finaxis.platform.accounting.application.reporting.TrialBalanceLine
import com.finaxis.platform.accounting.application.reporting.TrialBalanceQuery
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiExceptionHandler
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.api.ApiProblemFactory
import com.finaxis.platform.common.web.api.WebJsonConfiguration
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
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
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
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@WebMvcTest(controllers = [TrialBalanceExportController::class], useDefaultFilters = false)
@AutoConfigureMockMvc
@Import(
    WebJsonConfiguration::class,
    ApiJsonCodec::class,
    ApiProblemFactory::class,
    ApiExceptionHandler::class,
    ApiVersioningConfiguration::class,
    AccountingWebTestConfiguration::class,
    TrialBalanceExportController::class,
)
class TrialBalanceExportControllerTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
    ) {
        @MockitoBean
        private lateinit var contexts: AccountingContextLookup

        @MockitoBean
        private lateinit var exports: TrialBalanceExportService

        private val organisationId = uuidV7()
        private val actorId = uuidV7()
        private val url = "${ApiPaths.ACCOUNTING_REPORTS}/trial-balance/export"

        @BeforeEach
        fun installContext() {
            doReturn(AccountingContext(organisationId, null, actorId)).whenever(contexts).require()
        }

        @Test
        fun `the export is the caller's, takes the report's parameters and is a csv attachment`() {
            val branch = uuidV7()
            doReturn(trialBalance(branch)).whenever(exports).exportTrialBalance(any())

            val body =
                mockMvc
                    .get(url) {
                        param("from", "01-01-2027")
                        param("to", "31-01-2027")
                        param("branch_id", branch.toString())
                        param("exclude_closing_journals", "true")
                        with(authentication(token()))
                    }.andExpect {
                        status { isOk() }
                        header {
                            string("Content-Type", "text/csv;charset=UTF-8")
                            string(
                                "Content-Disposition",
                                "attachment; filename=\"trial-balance-01-01-2027-31-01-2027.csv\"",
                            )
                            string("Cache-Control", "no-store")
                        }
                    }.andReturn()
                    .response.contentAsString

            val records = body.split("\r\n")
            assertEquals(TrialBalanceCsv.COLUMNS.joinToString(","), records[0])
            assertTrue(records[1].contains("ASSET,0,1000.100000,0,1000.100000,1000.100000,0,KES,"))
            assertTrue(records[1].endsWith(",KES,0,1000.100000,0,1000.100000"))
            assertEquals("", records[2], "records end with CRLF")
            val query = argumentCaptor<TrialBalanceQuery>()
            verify(exports).exportTrialBalance(query.capture())
            assertEquals(
                TrialBalanceQuery(
                    organisationId,
                    actorId,
                    branch,
                    null,
                    LocalDate.of(2027, 1, 1),
                    LocalDate.of(2027, 1, 31),
                    excludeClosingJournals = true,
                ),
                query.firstValue,
            )
        }

        @Test
        fun `a period scope is passed through`() {
            val period = uuidV7()
            doReturn(trialBalance(null)).whenever(exports).exportTrialBalance(any())

            mockMvc
                .get(url) {
                    param("fiscal_period_id", period.toString())
                    with(authentication(token()))
                }.andExpect { status { isOk() } }

            val query = argumentCaptor<TrialBalanceQuery>()
            verify(exports).exportTrialBalance(query.capture())
            assertEquals(
                TrialBalanceQuery(organisationId, actorId, null, period, null, null),
                query.firstValue,
            )
        }

        @Test
        fun `a malformed parameter is a 400 and reaches no service`() {
            listOf(
                "from=2027-01-01&to=2027-01-31",
                "from=31-02-2026&to=01-03-2026",
                "from=01-01-2027&to=nope",
                "fiscal_period_id=nope",
                "from=01-01-2027&to=31-01-2027&branch_id=nope",
            ).forEach { query ->
                mockMvc
                    .get("$url?$query") { with(authentication(token())) }
                    .andExpect {
                        status { isBadRequest() }
                        jsonPath("$.code") { value("invalid_parameter") }
                    }
            }
            verifyNoInteractions(exports)
        }

        @Test
        fun `the service's refusals keep their status and code`() {
            doThrow(MissingPermissionException("accounting_report.export"))
                .whenever(exports)
                .exportTrialBalance(any())
            mockMvc
                .get("$url?from=01-01-2027&to=31-01-2027") { with(authentication(token())) }
                .andExpect {
                    status { isForbidden() }
                    jsonPath("$.detail") { value("Missing permission: accounting_report.export.") }
                }

            doThrow(
                InvalidRequestException(PostingErrorCodes.REPORT_EXPORT_TOO_LARGE, "Too many."),
            ).whenever(exports).exportTrialBalance(any())
            mockMvc
                .get("$url?from=01-01-2027&to=31-01-2027") { with(authentication(token())) }
                .andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value(PostingErrorCodes.REPORT_EXPORT_TOO_LARGE) }
                }
        }

        @Test
        fun `the route always answers csv whatever Accept says, and an error stays a problem`() {
            doReturn(trialBalance(null)).whenever(exports).exportTrialBalance(any())
            mockMvc
                .get("$url?from=01-01-2027&to=31-01-2027") {
                    accept = MediaType.APPLICATION_JSON
                    with(authentication(token()))
                }.andExpect {
                    status { isOk() }
                    header { string("Content-Type", "text/csv;charset=UTF-8") }
                }

            doThrow(
                InvalidRequestException(PostingErrorCodes.REPORT_EXPORT_TOO_LARGE, "Too many."),
            ).whenever(exports).exportTrialBalance(any())
            mockMvc
                .get("$url?from=01-01-2027&to=31-01-2027") {
                    accept = MediaType("text", "csv")
                    with(authentication(token()))
                }.andExpect {
                    status { isBadRequest() }
                    content { contentTypeCompatibleWith("application/problem+json") }
                    jsonPath("$.code") { value(PostingErrorCodes.REPORT_EXPORT_TOO_LARGE) }
                }
        }

        @Test
        fun `a platform-organisation context is refused and reaches no service`() {
            doReturn(AccountingContext(PlatformOrganisation.ID, null, actorId))
                .whenever(contexts)
                .require()

            mockMvc
                .get("$url?from=01-01-2027&to=31-01-2027") { with(authentication(token())) }
                .andExpect {
                    status { isForbidden() }
                    jsonPath("$.code") { value("tenant_context_required") }
                }
            verifyNoInteractions(exports)
        }

        private fun token() =
            AppPrincipalAuthenticationToken(
                AppPrincipal(
                    userId = actorId,
                    keycloakSubject = "user-$actorId",
                    organisationId = organisationId,
                    membershipId = uuidV7(),
                    email = "exporter@acct.test",
                    fullName = "Exporter",
                    permissions = setOf("accounting_report.export"),
                ),
            )

        private fun trialBalance(branchId: UUID?) =
            TrialBalance(
                functionalCurrencyCode = "KES",
                organisationId = organisationId,
                branchId = branchId,
                fiscalPeriodId = null,
                fromDate = LocalDate.of(2027, 1, 1),
                toDate = LocalDate.of(2027, 1, 31),
                lines =
                    listOf(
                        TrialBalanceLine(
                            accountId = uuidV7(),
                            accountCode = "1010",
                            accountName = "Cash",
                            accountClass = AccountClass.ASSET,
                            openingSigned = BigDecimal("0"),
                            debitMovement = BigDecimal("1000.100000"),
                            creditMovement = BigDecimal("0"),
                            closingSigned = BigDecimal("1000.100000"),
                            accountCurrencyCode = "KES",
                            accountCurrencyOpeningSigned = BigDecimal("0"),
                            accountCurrencyDebitMovement = BigDecimal("1000.100000"),
                            accountCurrencyCreditMovement = BigDecimal("0"),
                            accountCurrencyClosingSigned = BigDecimal("1000.100000"),
                        ),
                    ),
                totalDebit = BigDecimal("1000.100000"),
                totalCredit = BigDecimal("1000.100000"),
            )
    }
