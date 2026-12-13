package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.reporting.AccountBalanceReadQuery
import com.finaxis.platform.accounting.application.reporting.AccountBalanceView
import com.finaxis.platform.accounting.application.reporting.LedgerReportingService
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.common.application.ResourceNotFoundException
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
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest
import org.springframework.context.annotation.Import
import org.springframework.security.test.web.servlet.request
    .SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.assertEquals

@WebMvcTest(controllers = [AccountBalanceController::class], useDefaultFilters = false)
@AutoConfigureMockMvc
@Import(
    WebJsonConfiguration::class,
    ApiJsonCodec::class,
    ApiProblemFactory::class,
    ApiExceptionHandler::class,
    ApiVersioningConfiguration::class,
    AccountingWebTestConfiguration::class,
    AccountBalanceController::class,
)
class AccountBalanceControllerTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
    ) {
        @MockitoBean
        private lateinit var contexts: AccountingContextLookup

        @MockitoBean
        private lateinit var ledgerReports: LedgerReportingService

        private val organisationId = uuidV7()
        private val actorId = uuidV7()
        private val accountId = uuidV7()

        @BeforeEach
        fun installContext() {
            doReturn(AccountingContext(organisationId, null, actorId))
                .whenever(contexts)
                .require()
        }

        @Test
        fun `the balance is the caller's, both figures plain strings, no rescaling`() {
            val branch = uuidV7()
            doReturn(
                AccountBalanceView(
                    accountId = accountId,
                    branchId = branch,
                    asOfDate = LocalDate.of(2027, 1, 31),
                    functionalCurrencyCode = "KES",
                    balanceSigned = BigDecimal("12950.000000"),
                    accountCurrencyCode = "USD",
                    accountCurrencyBalanceSigned = BigDecimal("100.000000"),
                ),
            ).whenever(ledgerReports).accountBalance(any())

            mockMvc
                .get("${ApiPaths.ACCOUNTING_GL_ACCOUNTS}/$accountId/balance") {
                    param("branch_id", branch.toString())
                    with(authentication(token()))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.account_id") { value(accountId.toString()) }
                    jsonPath("$.branch_id") { value(branch.toString()) }
                    jsonPath("$.as_of_date") { value("31-01-2027") }
                    jsonPath("$.functional_currency_code") { value("KES") }
                    jsonPath("$.balance_signed") { value("12950.000000") }
                    jsonPath("$.account_currency_code") { value("USD") }
                    jsonPath("$.account_currency_balance_signed") { value("100.000000") }
                }

            val query = argumentCaptor<AccountBalanceReadQuery>()
            verify(ledgerReports).accountBalance(query.capture())
            assertEquals(
                AccountBalanceReadQuery(organisationId, actorId, accountId, branch),
                query.firstValue,
            )
        }

        @Test
        fun `a malformed id or branch is a 400 and reaches no service`() {
            listOf(
                "${ApiPaths.ACCOUNTING_GL_ACCOUNTS}/not-a-uuid/balance",
                "${ApiPaths.ACCOUNTING_GL_ACCOUNTS}/$accountId/balance?branch_id=nope",
            ).forEach { path ->
                mockMvc
                    .get(path) { with(authentication(token())) }
                    .andExpect { status { isBadRequest() } }
            }
            verify(ledgerReports, never()).accountBalance(any())
        }

        @Test
        fun `an unknown account is the service's 404`() {
            doThrow(
                ResourceNotFoundException(
                    code = PostingErrorCodes.GL_ACCOUNT_NOT_FOUND,
                    safeDetail = "No such account exists for this organisation.",
                ),
            ).whenever(ledgerReports).accountBalance(any())

            mockMvc
                .get("${ApiPaths.ACCOUNTING_GL_ACCOUNTS}/$accountId/balance") {
                    with(authentication(token()))
                }.andExpect {
                    status { isNotFound() }
                    jsonPath("$.code") { value("accounting.gl_account_not_found") }
                }
        }

        private fun token() =
            AppPrincipalAuthenticationToken(
                AppPrincipal(
                    userId = actorId,
                    keycloakSubject = "user-$actorId",
                    organisationId = organisationId,
                    membershipId = uuidV7(),
                    email = "reader@acct.test",
                    fullName = "Reader",
                    permissions = setOf("accounting_report.view"),
                ),
            )
    }
