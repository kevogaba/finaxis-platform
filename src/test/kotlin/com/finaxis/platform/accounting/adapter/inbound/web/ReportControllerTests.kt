package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.reporting.AccountLedgerPage
import com.finaxis.platform.accounting.application.reporting.AccountLedgerQuery
import com.finaxis.platform.accounting.application.reporting.AccountRollup
import com.finaxis.platform.accounting.application.reporting.AccountRollupNode
import com.finaxis.platform.accounting.application.reporting.AccountRollupQuery
import com.finaxis.platform.accounting.application.reporting.BalanceSheet
import com.finaxis.platform.accounting.application.reporting.BalanceSheetQuery
import com.finaxis.platform.accounting.application.reporting.FinancialStatementLine
import com.finaxis.platform.accounting.application.reporting.FinancialStatementSectionView
import com.finaxis.platform.accounting.application.reporting.FinancialStatementService
import com.finaxis.platform.accounting.application.reporting.IncomeStatement
import com.finaxis.platform.accounting.application.reporting.IncomeStatementQuery
import com.finaxis.platform.accounting.application.reporting.LedgerMovement
import com.finaxis.platform.accounting.application.reporting.LedgerReportingService
import com.finaxis.platform.accounting.application.reporting.ReportingAccount
import com.finaxis.platform.accounting.application.reporting.StatementSection
import com.finaxis.platform.accounting.application.reporting.TrialBalance
import com.finaxis.platform.accounting.application.reporting.TrialBalanceLine
import com.finaxis.platform.accounting.application.reporting.TrialBalanceQuery
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.common.application.InvalidOperationException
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
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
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
import java.util.UUID
import kotlin.test.assertEquals

@WebMvcTest(controllers = [ReportController::class], useDefaultFilters = false)
@AutoConfigureMockMvc
@Import(
    WebJsonConfiguration::class,
    ApiJsonCodec::class,
    ApiProblemFactory::class,
    ApiExceptionHandler::class,
    ApiVersioningConfiguration::class,
    AccountingWebTestConfiguration::class,
    ReportController::class,
)
@Suppress("LargeClass", "TooManyFunctions")
class ReportControllerTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
    ) {
        @MockitoBean
        private lateinit var contexts: AccountingContextLookup

        @MockitoBean
        private lateinit var ledgerReports: LedgerReportingService

        @MockitoBean
        private lateinit var statements: FinancialStatementService

        private val organisationId = uuidV7()
        private val actorId = uuidV7()
        private val context = AccountingContext(organisationId, null, actorId)

        @BeforeEach
        fun installContext() {
            doReturn(context).whenever(contexts).require()
        }

        @Test
        fun `the trial balance is the caller's, strict dates, and plain unrescaled strings`() {
            val branch = uuidV7()
            doReturn(trialBalance(branch)).whenever(ledgerReports).trialBalance(any())

            mockMvc
                .get("${ApiPaths.ACCOUNTING_REPORTS}/trial-balance") {
                    param("from", "01-01-2027")
                    param("to", "31-01-2027")
                    param("branch_id", branch.toString())
                    with(authentication(token()))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.branch_id") { value(branch.toString()) }
                    jsonPath("$.from_date") { value("01-01-2027") }
                    jsonPath("$.lines[0].account_code") { value("1010") }
                    jsonPath("$.lines[0].opening_signed") { value("0") }
                    jsonPath("$.lines[0].debit_movement") { value("1000.100000") }
                    jsonPath("$.lines[0].closing_debit") { value("1000.100000") }
                    jsonPath("$.lines[0].closing_credit") { value("0") }
                    jsonPath("$.total_debit") { value("1000.100000") }
                    jsonPath("$.balanced") { value(true) }
                    jsonPath("$.organisation_id") { doesNotExist() }
                }

            val query = argumentCaptor<TrialBalanceQuery>()
            verify(ledgerReports).trialBalance(query.capture())
            assertEquals(
                TrialBalanceQuery(
                    organisationId,
                    actorId,
                    branch,
                    null,
                    LocalDate.of(2027, 1, 1),
                    LocalDate.of(2027, 1, 31),
                ),
                query.firstValue,
            )
        }

        @Test
        fun `a period names its own window and a date range may be left to the service`() {
            val period = uuidV7()
            doReturn(trialBalance(null)).whenever(ledgerReports).trialBalance(any())

            mockMvc
                .get("${ApiPaths.ACCOUNTING_REPORTS}/trial-balance") {
                    param("fiscal_period_id", period.toString())
                    with(authentication(token()))
                }.andExpect { status { isOk() } }

            val query = argumentCaptor<TrialBalanceQuery>()
            verify(ledgerReports).trialBalance(query.capture())
            assertEquals(
                TrialBalanceQuery(organisationId, actorId, null, period, null, null),
                query.firstValue,
            )
        }

        @Test
        fun `the ledger passes its sealed cursor through untouched and prints plain strings`() {
            val account = uuidV7()
            doReturn(ledgerPage(account, "sealed.cursor.token"))
                .whenever(ledgerReports)
                .accountLedger(any())

            mockMvc
                .get("${ApiPaths.ACCOUNTING_REPORTS}/gl-accounts/$account/ledger") {
                    param("from", "01-01-2027")
                    param("to", "31-01-2027")
                    param("cursor", "opaque-token-from-the-previous-page")
                    param("size", "2")
                    with(authentication(token()))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.account_id") { value(account.toString()) }
                    jsonPath("$.account_code") { value("1010") }
                    jsonPath("$.account_name") { value("Cash") }
                    jsonPath("$.account_class") { value("ASSET") }
                    jsonPath("$.opening_signed") { value("5.000000") }
                    jsonPath("$.functional_currency_code") { value("KES") }
                    jsonPath("$.account_currency_code") { value("USD") }
                    jsonPath("$.account_currency_opening_signed") { value("0.040000") }
                    jsonPath("$.movements[0].entry_number") { value("7") }
                    jsonPath("$.movements[0].debit") { value("1000.100000") }
                    jsonPath("$.movements[0].running_balance_signed") { value("1005.100000") }
                    jsonPath("$.movements[0].account_currency_debit") { value("7.700000") }
                    jsonPath("$.movements[0].account_currency_credit") { value("0") }
                    jsonPath("$.movements[0].account_currency_running_balance_signed") {
                        value("7.740000")
                    }
                    jsonPath("$.closing_signed") { value("1005.100000") }
                    jsonPath("$.account_currency_closing_signed") { value("7.740000") }
                    jsonPath("$.next_cursor") { value("sealed.cursor.token") }
                }

            val query = argumentCaptor<AccountLedgerQuery>()
            verify(ledgerReports).accountLedger(query.capture())
            assertEquals(
                AccountLedgerQuery(
                    organisationId,
                    actorId,
                    account,
                    LocalDate.of(2027, 1, 1),
                    LocalDate.of(2027, 1, 31),
                    null,
                    "opaque-token-from-the-previous-page",
                    2,
                ),
                query.firstValue,
            )
        }

        @Test
        fun `a refused, stale or invalid cursor is the service's own named refusal`() {
            val account = uuidV7()
            listOf(PostingErrorCodes.REPORT_CURSOR_INVALID, PostingErrorCodes.REPORT_CURSOR_STALE)
                .forEach { code ->
                    doThrow(InvalidOperationException(code = code, safeDetail = "Restart."))
                        .whenever(ledgerReports)
                        .accountLedger(any())

                    mockMvc
                        .get("${ApiPaths.ACCOUNTING_REPORTS}/gl-accounts/$account/ledger") {
                            param("from", "01-01-2027")
                            param("to", "31-01-2027")
                            param("cursor", "whatever")
                            with(authentication(token()))
                        }.andExpect {
                            status { isUnprocessableContent() }
                            jsonPath("$.code") { value(code) }
                        }
                }
            doThrow(MissingPermissionException("accounting_report.view"))
                .whenever(ledgerReports)
                .accountLedger(any())
            mockMvc
                .get("${ApiPaths.ACCOUNTING_REPORTS}/gl-accounts/$account/ledger") {
                    param("from", "01-01-2027")
                    param("to", "31-01-2027")
                    with(authentication(token()))
                }.andExpect { status { isForbidden() } }
        }

        @Test
        fun `the roll-up passes its root, scope and branch and prints signed strings`() {
            val root = uuidV7()
            val node =
                AccountRollupNode(
                    accountId = root,
                    accountCode = "1000",
                    accountName = "Assets",
                    accountClass = AccountClass.ASSET,
                    parentAccountId = null,
                    depth = 0,
                    ownSigned = BigDecimal("0"),
                    subtreeSigned = BigDecimal("-12.500000"),
                )
            val period = uuidV7()
            doReturn(
                AccountRollup(
                    functionalCurrencyCode = "KES",
                    branchId = null,
                    fiscalPeriodId = period,
                    fromDate = LocalDate.of(2027, 1, 1),
                    toDate = LocalDate.of(2027, 1, 31),
                    nodes = listOf(node),
                ),
            ).whenever(ledgerReports).rollup(any())

            mockMvc
                .get("${ApiPaths.ACCOUNTING_REPORTS}/account-rollup") {
                    param("root_account_id", root.toString())
                    param("from", "01-01-2027")
                    param("to", "31-01-2027")
                    with(authentication(token()))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.functional_currency_code") { value("KES") }
                    jsonPath("$.branch_id") { value(null) }
                    jsonPath("$.fiscal_period_id") { value(period.toString()) }
                    jsonPath("$.from_date") { value("01-01-2027") }
                    jsonPath("$.to_date") { value("31-01-2027") }
                    jsonPath("$.items[0].subtree_signed") { value("-12.500000") }
                    jsonPath("$.items[0].own_signed") { value("0") }
                    jsonPath("$.items[0].depth") { value(0) }
                }

            val query = argumentCaptor<AccountRollupQuery>()
            verify(ledgerReports).rollup(query.capture())
            assertEquals(
                AccountRollupQuery(
                    organisationId,
                    actorId,
                    root,
                    null,
                    null,
                    LocalDate.of(2027, 1, 1),
                    LocalDate.of(2027, 1, 31),
                ),
                query.firstValue,
            )
        }

        @Test
        fun `the balance sheet takes an as-of date and prints profit since inception`() {
            doReturn(balanceSheet()).whenever(statements).balanceSheet(any())

            mockMvc
                .get("${ApiPaths.ACCOUNTING_REPORTS}/balance-sheet") {
                    param("as_of", "31-01-2027")
                    with(authentication(token()))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.as_of_date") { value("31-01-2027") }
                    jsonPath("$.assets.section") { value("ASSETS") }
                    jsonPath("$.functional_currency_code") { value("EUR") }
                    jsonPath("$.assets.lines[0].amount") { value("40.250000") }
                    jsonPath("$.assets.lines[0].account_currency_code") { value("USD") }
                    jsonPath("$.assets.lines[0].account_currency_signed_amount") {
                        value("12.500000")
                    }
                    jsonPath("$.assets.lines[0].account_currency_amount") { value("12.500000") }
                    jsonPath("$.current_earnings") { value("40.250000") }
                    jsonPath("$.total_assets") { value("40.250000") }
                    jsonPath("$.books_opened_on") { value("14-01-2027") }
                    jsonPath("$.balanced") { value(true) }
                }

            val query = argumentCaptor<BalanceSheetQuery>()
            verify(statements).balanceSheet(query.capture())
            assertEquals(
                BalanceSheetQuery(organisationId, actorId, LocalDate.of(2027, 1, 31), null),
                query.firstValue,
            )
        }

        @Test
        fun `the income statement passes its scope and prints plain strings`() {
            val period = uuidV7()
            doReturn(incomeStatement(period)).whenever(statements).incomeStatement(any())

            mockMvc
                .get("${ApiPaths.ACCOUNTING_REPORTS}/income-statement") {
                    param("fiscal_period_id", period.toString())
                    with(authentication(token()))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.fiscal_period_id") { value(period.toString()) }
                    jsonPath("$.functional_currency_code") { value("KES") }
                    jsonPath("$.net_income") { value("-3.000000") }
                    jsonPath("$.books_opened_on") { value("14-01-2027") }
                    jsonPath("$.covers_from") { value("15-01-2027") }
                    jsonPath("$.expenses.section") { value("EXPENSES") }
                    jsonPath("$.expenses.lines[0].account_currency_code") { doesNotExist() }
                }

            val query = argumentCaptor<IncomeStatementQuery>()
            verify(statements).incomeStatement(query.capture())
            assertEquals(
                IncomeStatementQuery(organisationId, actorId, null, period, null, null),
                query.firstValue,
            )
        }

        @Test
        fun `a missing, malformed or non-canonical parameter is a 400 and reaches no service`() {
            val account = uuidV7()
            val bad =
                listOf(
                    "trial-balance?from=31-02-2027&to=01-03-2027",
                    "trial-balance?from=2027-01-01&to=2027-01-31",
                    "trial-balance?from=1-1-2027&to=31-01-2027",
                    "trial-balance?fiscal_period_id=nope",
                    "trial-balance?from=01-01-2027&to=31-01-2027&branch_id=nope",
                    "account-rollup?root_account_id=nope",
                    "account-rollup?from=2027-01-01&to=31-01-2027",
                    "balance-sheet",
                    "balance-sheet?as_of=2027-01-31",
                    "balance-sheet?as_of=31-01-2027&branch_id=nope",
                    "income-statement?from=nope&to=31-01-2027",
                    "gl-accounts/$account/ledger",
                    "gl-accounts/$account/ledger?from=01-01-2027",
                    "gl-accounts/$account/ledger?from=2027-01-01&to=31-01-2027",
                    "gl-accounts/$account/ledger?from=01-01-2027&to=31-01-2027&size=x",
                    "gl-accounts/not-a-uuid/ledger?from=01-01-2027&to=31-01-2027",
                )
            bad.forEach { path ->
                mockMvc
                    .get("${ApiPaths.ACCOUNTING_REPORTS}/$path") {
                        with(authentication(token()))
                    }.andExpect { status { isBadRequest() } }
            }
            verify(ledgerReports, never()).trialBalance(any())
            verify(ledgerReports, never()).accountLedger(any())
            verify(ledgerReports, never()).rollup(any())
            verify(statements, never()).balanceSheet(any())
            verify(statements, never()).incomeStatement(any())
        }

        @Test
        fun `the services' window, scope and branch refusals are named 4xx, never a 500`() {
            listOf(
                PostingErrorCodes.REPORT_RANGE_INVALID,
                PostingErrorCodes.REPORT_RANGE_TOO_WIDE,
                PostingErrorCodes.REPORT_SCOPE_INVALID,
                PostingErrorCodes.BRANCH_NOT_IN_ORGANISATION,
            ).forEach { code ->
                doThrow(InvalidOperationException(code = code, safeDetail = "Refused."))
                    .whenever(ledgerReports)
                    .trialBalance(any())
                mockMvc
                    .get("${ApiPaths.ACCOUNTING_REPORTS}/trial-balance") {
                        param("from", "01-01-2027")
                        param("to", "31-01-2027")
                        with(authentication(token()))
                    }.andExpect {
                        status { isUnprocessableContent() }
                        jsonPath("$.code") { value(code) }
                    }
            }
        }

        @Test
        fun `a platform-organisation context is refused on every route and reaches no service`() {
            doReturn(AccountingContext(PlatformOrganisation.ID, null, actorId))
                .whenever(contexts)
                .require()
            val account = uuidV7()
            listOf(
                "trial-balance?from=01-01-2027&to=31-01-2027",
                "gl-accounts/$account/ledger?from=01-01-2027&to=31-01-2027",
                "account-rollup?from=01-01-2027&to=31-01-2027",
                "balance-sheet?as_of=31-01-2027",
                "income-statement?from=01-01-2027&to=31-01-2027",
            ).forEach { route ->
                mockMvc
                    .get("${ApiPaths.ACCOUNTING_REPORTS}/$route") {
                        with(authentication(token()))
                    }.andExpect {
                        status { isForbidden() }
                        jsonPath("$.code") { value("tenant_context_required") }
                    }
            }

            verifyNoInteractions(ledgerReports, statements)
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

        private fun ledgerPage(
            account: UUID,
            next: String?,
        ) = AccountLedgerPage(
            account =
                ReportingAccount(
                    accountId = account,
                    accountCode = "1010",
                    accountName = "Cash",
                    accountClass = AccountClass.ASSET,
                    accountUsage = AccountUsage.POSTABLE,
                    isContraAccount = false,
                    currencyCode = "USD",
                ),
            branchId = null,
            fromDate = LocalDate.of(2027, 1, 1),
            toDate = LocalDate.of(2027, 1, 31),
            functionalCurrencyCode = "KES",
            openingSigned = BigDecimal("5.000000"),
            accountCurrencyOpeningSigned = BigDecimal("0.040000"),
            movements =
                listOf(
                    LedgerMovement(
                        lineId = uuidV7(),
                        journalEntryId = uuidV7(),
                        entryNumber = 7,
                        entryType = "MANUAL",
                        postingDate = LocalDate.of(2027, 1, 15),
                        branchId = null,
                        debit = BigDecimal("1000.100000"),
                        credit = BigDecimal("0"),
                        narrative = "Rent",
                        sourceModule = "accounting",
                        subledgerReference = null,
                        accountCurrencyDebit = BigDecimal("7.700000"),
                        accountCurrencyCredit = BigDecimal("0"),
                        runningBalanceSigned = BigDecimal("1005.100000"),
                        accountCurrencyRunningBalanceSigned = BigDecimal("7.740000"),
                    ),
                ),
            closingSigned = BigDecimal("1005.100000"),
            accountCurrencyClosingSigned = BigDecimal("7.740000"),
            nextCursor = next,
        )

        private fun section(
            section: StatementSection,
            accountClass: AccountClass,
            amount: String,
            ownCurrency: Boolean = true,
        ) = FinancialStatementSectionView(
            section = section,
            lines =
                if (BigDecimal(amount).signum() == 0) {
                    emptyList()
                } else {
                    listOf(
                        FinancialStatementLine(
                            accountId = uuidV7(),
                            accountCode = "1010",
                            accountName = "Account",
                            accountClass = accountClass,
                            parentAccountId = null,
                            depth = 0,
                            signedAmount = BigDecimal(amount),
                            amount = BigDecimal(amount),
                            accountCurrencyCode = "USD".takeIf { ownCurrency },
                            accountCurrencySignedAmount =
                                BigDecimal("12.500000").takeIf { ownCurrency },
                            accountCurrencyAmount = BigDecimal("12.500000").takeIf { ownCurrency },
                        ),
                    )
                },
            total = BigDecimal(amount),
        )

        private fun balanceSheet() =
            BalanceSheet(
                organisationId = organisationId,
                functionalCurrencyCode = "EUR",
                branchId = null,
                asOfDate = LocalDate.of(2027, 1, 31),
                assets = section(StatementSection.ASSETS, AccountClass.ASSET, "40.250000"),
                liabilities = section(StatementSection.LIABILITIES, AccountClass.LIABILITY, "0"),
                equity = section(StatementSection.EQUITY, AccountClass.EQUITY, "0"),
                currentEarnings = BigDecimal("40.250000"),
                totalAssets = BigDecimal("40.250000"),
                totalLiabilitiesAndEquity = BigDecimal("40.250000"),
                booksOpenedOn = LocalDate.of(2027, 1, 14),
            )

        private fun incomeStatement(period: UUID) =
            IncomeStatement(
                organisationId = organisationId,
                functionalCurrencyCode = "KES",
                branchId = null,
                fiscalPeriodId = period,
                fromDate = LocalDate.of(2027, 1, 1),
                toDate = LocalDate.of(2027, 1, 31),
                income = section(StatementSection.INCOME, AccountClass.INCOME, "0", false),
                expenses =
                    section(StatementSection.EXPENSES, AccountClass.EXPENSE, "3.000000", false),
                netIncome = BigDecimal("-3.000000"),
                booksOpenedOn = LocalDate.of(2027, 1, 14),
                coversFrom = LocalDate.of(2027, 1, 15),
            )
    }
