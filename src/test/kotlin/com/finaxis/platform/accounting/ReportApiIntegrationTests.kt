package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.manual.CreateManualJournalCommand
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.ReportingLineFixture
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.ORGANISATION_REGULATORY_BINDING
import com.finaxis.platform.jooq.tables.references.REPORTING_LINE
import com.finaxis.platform.jooq.tables.references.USER_ROLE_ASSIGNMENT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.test.web.servlet.request
    .SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.context.TestConstructor
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The accounting report REST surface over HTTP (#52, ADR 0051 decision 9): trial balance, account
 * ledger, chart roll-up, balance sheet and income statement through the real security chain, the
 * services and PostgreSQL.
 *
 * Journals are posted by the manual-journal path, and every tenant gets fresh users. The routes
 * carry no coarse authority gate, so what a caller may read is the database's grants, which the
 * branch tests set per user, down to the seeded `BRANCH_MANAGER` role.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("TooManyFunctions", "LargeClass")
class ReportApiIntegrationTests(
    private val mockMvc: MockMvc,
    private val dsl: DSLContext,
    private val manual: ManualJournalService,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val fx = ManualJournalFixture(dsl, manual, tenants, schema)
    private val json = JsonMapper.builder().build()

    @Test
    fun `every report reads plain strings and agrees with what was posted`() {
        val tenant = tenant("rpt-read")
        val other = tenant("rpt-read-other")
        post(other, "999.00")
        post(tenant, "100.00")
        post(tenant, "25.50")
        val reader = tenant.checker

        val balance = get(tenant, reader, "$BASE/trial-balance?${window(tenant)}")
        assertTrue(balance.get("balanced").asBoolean())
        assertEquals("125.500000", balance.text("total_debit"))
        assertEquals("125.500000", balance.text("total_credit"))
        val cash = line(balance, "1010")
        assertEquals("-125.500000", cash.text("closing_signed"))
        assertEquals("125.500000", cash.text("credit_movement"))
        assertEquals("125.500000", cash.text("closing_credit"))
        assertEquals("0", cash.text("closing_debit"))
        // Always present, and equal to the functional figures for a functional-currency account.
        assertEquals("KES", balance.text("functional_currency_code"))
        assertEquals("KES", cash.text("account_currency_code"))
        assertEquals("-125.500000", cash.text("account_currency_closing_signed"))
        assertEquals("125.500000", cash.text("account_currency_credit_movement"))
        assertEquals("0", cash.text("account_currency_debit_movement"))
        listOf(
            "opening_signed",
            "debit_movement",
            "credit_movement",
            "closing_signed",
            "closing_debit",
            "closing_credit",
        ).forEach { assertTrue(cash.get(it).isString, "$it is a JSON string, never a number") }
        assertEquals("125.500000", line(balance, "5010").text("debit_movement"))

        val period = get(tenant, reader, "$BASE/trial-balance?fiscal_period_id=${tenant.periodId}")
        assertEquals("125.500000", period.text("total_debit"))
        assertEquals(tenant.periodId.toString(), period.text("fiscal_period_id"))

        val rollup = get(tenant, reader, "$BASE/account-rollup?${window(tenant)}")
        assertEquals("KES", rollup.text("functional_currency_code"))
        val monthEnd = YearMonth.from(tenant.businessDate).atEndOfMonth()
        assertEquals(format(monthEnd), rollup.text("to_date"))
        val items = rollup.get("items").values().associateBy { it.text("account_code") }
        assertEquals("-125.500000", items.getValue("1010").text("own_signed"))
        assertEquals("125.500000", items.getValue("5010").text("subtree_signed"))

        val sheet = get(tenant, reader, "$BASE/balance-sheet?as_of=${format(tenant.businessDate)}")
        assertTrue(sheet.get("balanced").asBoolean())
        // No year-end close exists (#370): every expense so far is current earnings.
        assertEquals("-125.500000", sheet.text("current_earnings"))
        assertEquals("-125.500000", sheet.text("total_assets"))
        assertEquals("-125.500000", sheet.text("total_liabilities_and_equity"))
        assertEquals("ASSETS", sheet.get("assets").text("section"))

        val income = get(tenant, reader, "$BASE/income-statement?${window(tenant)}")
        assertEquals("-125.500000", income.text("net_income"))
        assertEquals("KES", income.text("functional_currency_code"))
        assertTrue(income.get("books_opened_on").isNull, "no opening batch was posted")
        assertEquals(income.text("from_date"), income.text("covers_from"))
        assertEquals("EXPENSES", income.get("expenses").text("section"))
        assertEquals("125.500000", income.get("expenses").text("total"))
        listOf(balance, rollup, sheet, income).forEach { assertNoInternals(it) }
        assertFalse(balance.toString().contains(other.organisationId.toString()))
    }

    @Test
    fun `the cash flow and changes in equity read plain strings, with a comparative on request`() {
        val tenant = tenant("rpt-classified")
        post(tenant, "100.00")
        val reader = tenant.checker
        val cashFlowPath = "$BASE/cash-flow-statement?${window(tenant)}"
        val unclassified = getRaw(tenant, reader, cashFlowPath).andReturn().response
        assertEquals(422, unclassified.status, unclassified.contentAsString)
        assertEquals(
            PostingErrorCodes.STATEMENT_ACCOUNTS_UNCLASSIFIED,
            json.readTree(unclassified.contentAsString).text("code"),
        )
        classify(tenant)

        val cashFlow = get(tenant, reader, cashFlowPath)
        assertEquals("en", cashFlow.text("language_code"))
        assertEquals("KES", cashFlow.text("functional_currency_code"))
        assertEquals("-100.000000", cashFlow.text("net_income"))
        assertEquals("-100.000000", cashFlow.text("net_change_in_cash"))
        assertEquals("-100.000000", cashFlow.text("closing_cash"))
        assertTrue(cashFlow.get("operating").get("total").isString)
        assertTrue(cashFlow.get("comparative").isNull, "no comparative unless asked")
        assertNoInternals(cashFlow)

        val equity = get(tenant, reader, "$BASE/changes-in-equity?${window(tenant)}")
        assertEquals("-100.000000", equity.get("total").text("closing"))
        assertEquals("-100.000000", equity.get("unclosed_earnings").text("surplus"))
        assertTrue(equity.get("components").size() > 0, "every equity line of the pack")

        listOf(
            cashFlowPath,
            "$BASE/changes-in-equity?${window(tenant)}",
            "$BASE/income-statement?${window(tenant)}",
            "$BASE/balance-sheet?as_of=${format(tenant.businessDate)}",
        ).forEach { path ->
            val prior = get(tenant, reader, "$path&comparative=true").get("comparative")
            assertFalse(prior.isNull, path)
        }
        refusedReport(
            tenant,
            "changes-in-equity?${window(tenant)}&language_code=fr",
            422,
            PostingErrorCodes.STATEMENT_LANGUAGE_UNAVAILABLE,
        )
    }

    /** Classifies the tenant's two accounts to lines of its pack, as the database allows. */
    private fun classify(tenant: ManualJournalFixture.Tenant) {
        listOf(
            tenant.cashAccountId to "CASH_EQUIVALENTS",
            tenant.expenseAccountId to null,
        ).forEach { (accountId, lineCode) ->
            if (lineCode != null) {
                val lineId =
                    dsl
                        .select(REPORTING_LINE.ID)
                        .from(REPORTING_LINE)
                        .join(ORGANISATION_REGULATORY_BINDING)
                        .on(ORGANISATION_REGULATORY_BINDING.PACK_ID.eq(REPORTING_LINE.PACK_ID))
                        .where(
                            ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID
                                .eq(tenant.organisationId),
                        ).and(REPORTING_LINE.SCHEME.eq("CASH_FLOW"))
                        .and(REPORTING_LINE.LINE_CODE.eq(lineCode))
                        .fetchOne(REPORTING_LINE.ID)!!
                ReportingLineFixture.classification(dsl, tenant.organisationId, accountId, lineId)
            }
        }
    }

    @Test
    fun `the published schemas type every report amount as a string`() {
        val body =
            mockMvc
                .get("/v3/api-docs")
                .andReturn()
                .response.contentAsString
        val schemas = json.readTree(body).get("components").get("schemas")
        val money = moneyFields()
        money.forEach { (schemaName, fields) ->
            fields.forEach { field ->
                val type =
                    schemas
                        .get(schemaName)
                        .get("properties")
                        .get(field)
                        .get("type")
                assertEquals("string", type.asString(), "$schemaName.$field is a string")
            }
        }
        // ADR 0053 decision 8: a balance-sheet line's own-currency fields are always present, so
        // the document marks them required and never nullable.
        val lineSchema = schemas.get("BalanceSheetLineResponse")
        listOf(
            "account_currency_code",
            "account_currency_signed_amount",
            "account_currency_amount",
        ).forEach { field ->
            assertTrue(
                lineSchema.get("required").values().any { it.asString() == field },
                "BalanceSheetLineResponse.$field is required",
            )
            assertEquals(
                "string",
                lineSchema
                    .get("properties")
                    .get(field)
                    .get("type")
                    .asString(),
                "BalanceSheetLineResponse.$field is a plain string",
            )
        }
    }

    private fun moneyFields(): Map<String, List<String>> =
        mapOf(
            "TrialBalanceLineResponse" to
                listOf(
                    "opening_signed",
                    "debit_movement",
                    "credit_movement",
                    "closing_signed",
                    "closing_debit",
                    "closing_credit",
                    "account_currency_opening_signed",
                    "account_currency_debit_movement",
                    "account_currency_credit_movement",
                    "account_currency_closing_signed",
                ),
            "TrialBalanceResponse" to listOf("total_debit", "total_credit"),
            "LedgerMovementResponse" to
                listOf(
                    "debit",
                    "credit",
                    "running_balance_signed",
                    "account_currency_debit",
                    "account_currency_credit",
                    "account_currency_running_balance_signed",
                ),
            "AccountLedgerPageResponse" to
                listOf(
                    "opening_signed",
                    "closing_signed",
                    "account_currency_opening_signed",
                    "account_currency_closing_signed",
                ),
            "AccountRollupNodeResponse" to listOf("own_signed", "subtree_signed"),
            "FinancialStatementLineResponse" to listOf("signed_amount", "amount"),
            "BalanceSheetLineResponse" to
                listOf(
                    "signed_amount",
                    "amount",
                    "account_currency_signed_amount",
                    "account_currency_amount",
                ),
            "BalanceSheetSectionResponse" to listOf("total"),
            "AccountBalanceResponse" to
                listOf("balance_signed", "account_currency_balance_signed"),
            "FinancialStatementSectionResponse" to listOf("total"),
            "BalanceSheetResponse" to
                listOf("current_earnings", "total_assets", "total_liabilities_and_equity"),
            "IncomeStatementResponse" to listOf("net_income"),
            "CashFlowLineResponse" to listOf("amount"),
            "CashFlowSectionResponse" to listOf("total"),
            "CashFlowStatementResponse" to
                listOf("opening_cash", "net_income", "net_change_in_cash", "closing_cash"),
            "EquityRowsResponse" to listOf("opening", "surplus", "closing"),
        )

    @Test
    fun `the ledger is a sealed keyset walk whose closing balance is the sum of the lines`() {
        val tenant = withBusinessDateOnTheThird(tenant("rpt-ledger"))
        val d0 = tenant.businessDate
        val d1 = d0.minusDays(1)
        listOf(d1, d1, d0, d0, d0).forEachIndexed { i, date -> post(tenant, "${i + 1}.00", date) }
        val path = "$BASE/gl-accounts/${tenant.cashAccountId}/ledger?${window(tenant)}&size=2"

        val first = get(tenant, tenant.checker, path)
        assertEquals("0", first.text("opening_signed"))
        assertEquals(2, first.get("movements").size())
        assertEquals("-3.000000", first.text("closing_signed"))
        assertEquals("-1.000000", first.get("movements").get(0).text("running_balance_signed"))
        // The cash account is in the functional currency, so its own-currency figures are the
        // functional ones, always present (ADR 0053 decision 8).
        assertEquals("KES", first.text("functional_currency_code"))
        assertEquals("KES", first.text("account_currency_code"))
        assertEquals("0", first.text("account_currency_opening_signed"))
        assertEquals("-3.000000", first.text("account_currency_closing_signed"))
        assertEquals(
            "-1.000000",
            first.get("movements").get(0).text("account_currency_running_balance_signed"),
        )
        assertEquals("1.000000", first.get("movements").get(0).text("account_currency_credit"))
        assertEquals("0", first.get("movements").get(0).text("account_currency_debit"))
        assertEquals("MANUAL", first.get("movements").get(0).text("entry_type"))
        assertTrue(
            first
                .get("movements")
                .get(0)
                .get("entry_number")
                .isString,
        )
        val cursor = first.text("next_cursor")

        val second = get(tenant, tenant.checker, "$path&cursor=$cursor")
        assertEquals("-3.000000", second.text("opening_signed"))
        assertEquals("-10.000000", second.text("closing_signed"))
        val third = get(tenant, tenant.checker, "$path&cursor=${second.text("next_cursor")}")
        assertEquals("-15.000000", third.text("closing_signed"))
        assertNull(third.optText("next_cursor"), "the last page has no cursor")
        assertEquals(1, third.get("movements").size())
        assertNoInternals(first)
    }

    @Test
    fun `a ledger cursor is refused for another actor, scope or seal`() {
        val tenant = withBusinessDateOnTheThird(tenant("rpt-cursor"))
        repeat(3) { post(tenant, "${it + 1}.00") }
        val account = tenant.cashAccountId
        val ledger = "$BASE/gl-accounts/$account/ledger"
        val path = "$ledger?${window(tenant)}&size=1"
        val cursor = get(tenant, tenant.checker, path).text("next_cursor")
        val stranger = fx.newAdministrator(tenant, "rpt-cursor-other")

        fun refused(
            actor: UUID,
            url: String,
            status: Int,
            code: String,
        ) {
            val response = getRaw(tenant, actor, url).andReturn().response
            assertEquals(status, response.status, "$url: ${response.contentAsString}")
            val problem = json.readTree(response.contentAsString)
            assertEquals(code, problem.text("code"))
            assertFalse(response.contentAsString.contains(cursor), "the token is not echoed")
        }
        // Another actor's token is refused: the seal binds the caller.
        refused(stranger, "$path&cursor=$cursor", 422, PostingErrorCodes.REPORT_CURSOR_INVALID)
        // Another window, another account and another branch.
        val narrower = "from=${format(tenant.businessDate.withDayOfMonth(2))}"
        refused(
            tenant.checker,
            "$BASE/gl-accounts/$account/ledger?$narrower&to=${format(tenant.businessDate)}" +
                "&size=1&cursor=$cursor",
            422,
            PostingErrorCodes.REPORT_CURSOR_INVALID,
        )
        refused(
            tenant.checker,
            "$BASE/gl-accounts/${tenant.expenseAccountId}/ledger?${window(tenant)}" +
                "&size=1&cursor=$cursor",
            422,
            PostingErrorCodes.REPORT_CURSOR_INVALID,
        )
        refused(
            tenant.checker,
            "$path&branch_id=${tenant.branchId}&cursor=$cursor",
            422,
            PostingErrorCodes.REPORT_CURSOR_INVALID,
        )
        // Forged, truncated and garbage tokens.
        val flipped = cursor.dropLast(1) + (if (cursor.last() == 'A') "B" else "A")
        listOf(flipped, cursor.dropLast(10), "garbage", "v1.a.b").forEach {
            refused(
                tenant.checker,
                "$path&cursor=$it",
                422,
                PostingErrorCodes.REPORT_CURSOR_INVALID,
            )
        }
        assertEquals(
            200,
            getRaw(tenant, tenant.checker, "$path&cursor=$cursor").andReturn().response.status,
        )
    }

    @Test
    fun `a line recorded behind the cursor makes the next page stale`() {
        val tenant = withBusinessDateOnTheThird(tenant("rpt-stale"))
        val d0 = tenant.businessDate
        listOf(d0.minusDays(1), d0.minusDays(1), d0, d0).forEachIndexed { i, date ->
            post(tenant, "${i + 1}.00", date)
        }
        val path = "$BASE/gl-accounts/${tenant.cashAccountId}/ledger?${window(tenant)}&size=2"
        val cursor = get(tenant, tenant.checker, path).text("next_cursor")

        // Recorded since the previous page read, and dated before the cursor's position.
        post(tenant, "50.00", d0.minusDays(2))

        val response = getRaw(tenant, tenant.checker, "$path&cursor=$cursor").andReturn().response
        assertEquals(422, response.status, response.contentAsString)
        assertEquals(
            PostingErrorCodes.REPORT_CURSOR_STALE,
            json.readTree(response.contentAsString).text("code"),
        )
        // Restarting from the first page works and now includes the line.
        val restarted = get(tenant, tenant.checker, path)
        assertEquals("-50.000000", restarted.get("movements").get(0).text("running_balance_signed"))
    }

    @Test
    fun `a malformed report request is a named 400, never a 500`() {
        val tenant = tenant("rpt-malformed")
        val account = tenant.cashAccountId
        val ok = "from=01-01-2027&to=31-01-2027"

        fun refused(
            path: String,
            status: Int,
            code: String,
        ) = refusedReport(tenant, path, status, code)
        refused("trial-balance?from=31-02-2026&to=01-03-2026", 400, "invalid_parameter")
        refused("trial-balance?from=2027-01-01&to=2027-01-31", 400, "invalid_parameter")
        refused("trial-balance?$ok&branch_id=not-a-uuid", 400, "invalid_parameter")
        refused("trial-balance?fiscal_period_id=nope", 400, "invalid_parameter")
        refused("balance-sheet", 400, "missing_parameter")
        refused("balance-sheet?as_of=2027-01-31", 400, "invalid_parameter")
        refused("gl-accounts/$account/ledger?from=01-01-2027", 400, "missing_parameter")
        refused("gl-accounts/$account/ledger?$ok&size=abc", 400, "invalid_parameter")
        refused("gl-accounts/nope/ledger?$ok", 400, "invalid_parameter")

        // The platform's pagination interceptor answers an out-of-range size before the service.
        refused("gl-accounts/$account/ledger?$ok&size=0", 400, "invalid_parameter")
        refused("gl-accounts/$account/ledger?$ok&size=101", 400, "invalid_parameter")
    }

    @Test
    fun `an unbounded or inconsistent report request is a named 4xx, never a 500`() {
        val tenant = tenant("rpt-bounds")
        val account = tenant.cashAccountId
        val ok = "from=01-01-2027&to=31-01-2027"

        fun refused(
            path: String,
            status: Int,
            code: String,
        ) = refusedReport(tenant, path, status, code)

        val wide = "from=01-01-2027&to=02-01-2028"
        val reversed = "from=31-01-2027&to=01-01-2027"
        listOf(
            "trial-balance",
            "account-rollup",
            "income-statement",
            "gl-accounts/$account/ledger",
        ).forEach { route ->
            refused("$route?$wide", 422, PostingErrorCodes.REPORT_RANGE_TOO_WIDE)
            refused("$route?$reversed", 422, PostingErrorCodes.REPORT_RANGE_INVALID)
            refused(
                "$route?$ok&branch_id=${uuidV7()}",
                422,
                PostingErrorCodes.BRANCH_NOT_IN_ORGANISATION,
            )
        }
        listOf("trial-balance", "account-rollup", "income-statement").forEach { route ->
            refused(route, 422, PostingErrorCodes.REPORT_SCOPE_INVALID)
            refused(
                "$route?$ok&fiscal_period_id=${tenant.periodId}",
                422,
                PostingErrorCodes.REPORT_SCOPE_INVALID,
            )
            refused(
                "$route?fiscal_period_id=${uuidV7()}",
                404,
                PostingErrorCodes.PERIOD_NOT_FOUND,
            )
        }
        refused(
            "balance-sheet?as_of=31-01-2027&branch_id=${uuidV7()}",
            422,
            PostingErrorCodes.BRANCH_NOT_IN_ORGANISATION,
        )
        refused(
            "gl-accounts/${uuidV7()}/ledger?$ok",
            404,
            PostingErrorCodes.GL_ACCOUNT_NOT_FOUND,
        )
        refused(
            "account-rollup?$ok&root_account_id=${uuidV7()}",
            404,
            PostingErrorCodes.GL_ACCOUNT_NOT_FOUND,
        )
        // The widest legal window, both ends included, is 366 days.
        getRaw(tenant, tenant.checker, "$BASE/trial-balance?from=01-01-2027&to=01-01-2028")
            .andExpect { status { isOk() } }
    }

    @Test
    fun `another tenant's account reads as unknown, never as a ledger`() {
        val tenant = tenant("rpt-foreign")
        val other = tenant("rpt-foreign-other")
        post(other, "7.00")

        getRaw(
            tenant,
            tenant.checker,
            "$BASE/gl-accounts/${other.cashAccountId}/ledger?${window(tenant)}",
        ).andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value(PostingErrorCodes.GL_ACCOUNT_NOT_FOUND) }
        }
    }

    @Test
    fun `reports are branch-aware, one identical 403 for a branch-scoped reader`() {
        val tenant = tenant("rpt-branch").also(::classify)
        val second = schema.insertBranch(tenant.organisationId, "SECOND")
        post(tenant, "10.00")
        post(tenant.copy(branchId = second), "20.00")
        val scoped = fx.newUser("rpt-branch-scoped")
        tenants.grantBranchPermissionsWithViews(
            tenant.organisationId,
            tenant.branchId,
            scoped,
            "accounting_report.view",
        )
        val own = "branch_id=${tenant.branchId}"
        val ownRoutes =
            listOf(
                "$BASE/trial-balance?${window(tenant)}&$own",
                "$BASE/account-rollup?${window(tenant)}&$own",
                "$BASE/gl-accounts/${tenant.cashAccountId}/ledger?${window(tenant)}&$own",
                "$BASE/balance-sheet?as_of=${format(tenant.businessDate)}&$own",
                "$BASE/income-statement?${window(tenant)}&$own",
                "$BASE/cash-flow-statement?${window(tenant)}&$own",
                "$BASE/changes-in-equity?${window(tenant)}&$own",
            )
        // Own branch: every report works and is the branch's alone.
        ownRoutes.forEach { path -> get(tenant, scoped, path) }
        val branchBalance = get(tenant, scoped, ownRoutes.first())
        assertEquals("10.000000", branchBalance.text("total_debit"))
        assertEquals(tenant.branchId.toString(), branchBalance.text("branch_id"))
        val tenantBalance = get(tenant, tenant.checker, "$BASE/trial-balance?${window(tenant)}")
        assertEquals("30.000000", tenantBalance.text("total_debit"))

        // Another branch, an unknown one and the unfiltered tenant-wide report: one answer.
        val refusals =
            listOf(
                "$BASE/trial-balance?${window(tenant)}",
                "$BASE/trial-balance?${window(tenant)}&branch_id=$second",
                "$BASE/trial-balance?${window(tenant)}&branch_id=${uuidV7()}",
                "$BASE/trial-balance?fiscal_period_id=${tenant.periodId}",
                "$BASE/account-rollup?${window(tenant)}",
                "$BASE/account-rollup?${window(tenant)}&branch_id=$second",
                "$BASE/gl-accounts/${tenant.cashAccountId}/ledger?${window(tenant)}",
                "$BASE/gl-accounts/${tenant.cashAccountId}/ledger?${window(tenant)}" +
                    "&branch_id=$second",
                "$BASE/balance-sheet?as_of=${format(tenant.businessDate)}",
                "$BASE/balance-sheet?as_of=${format(tenant.businessDate)}&branch_id=$second",
                "$BASE/income-statement?${window(tenant)}",
                "$BASE/income-statement?${window(tenant)}&branch_id=${uuidV7()}",
                "$BASE/cash-flow-statement?${window(tenant)}",
                "$BASE/cash-flow-statement?${window(tenant)}&branch_id=$second",
                "$BASE/changes-in-equity?${window(tenant)}",
                "$BASE/changes-in-equity?${window(tenant)}&branch_id=${uuidV7()}",
            ).map { path ->
                val response = getRaw(tenant, scoped, path).andReturn().response
                assertEquals(403, response.status, "$path: ${response.contentAsString}")
                json.readTree(response.contentAsString).let { it.text("code") to it.text("detail") }
            }.toSet()
        assertEquals(
            setOf("forbidden" to "Missing permission: accounting_report.view."),
            refusals,
            "an unknown branch, a foreign branch and the tenant-wide report are indistinguishable",
        )
    }

    @Test
    fun `a tenant-wide reader reads any branch and learns an unknown one is not the tenant's`() {
        val tenant = tenant("rpt-wide")
        val second = schema.insertBranch(tenant.organisationId, "SECOND")
        post(tenant, "10.00")
        post(tenant.copy(branchId = second), "20.00")

        val atSecond =
            get(tenant, tenant.checker, "$BASE/trial-balance?${window(tenant)}&branch_id=$second")
        assertEquals("20.000000", atSecond.text("total_debit"))
        val unknownBranch = "$BASE/trial-balance?${window(tenant)}&branch_id=${uuidV7()}"
        getRaw(tenant, tenant.checker, unknownBranch)
            .andExpect {
                status { isUnprocessableContent() }
                jsonPath("$.code") { value(PostingErrorCodes.BRANCH_NOT_IN_ORGANISATION) }
            }
    }

    @Test
    fun `report reads follow the grants, not the branch the session is selected on`() {
        val tenant = tenant("rpt-session")
        val second = schema.insertBranch(tenant.organisationId, "SECOND")
        post(tenant, "10.00")
        val scoped = fx.newUser("rpt-session-scoped")
        tenants.grantBranchPermissionsWithViews(
            tenant.organisationId,
            tenant.branchId,
            scoped,
            "accounting_report.view",
        )
        val own = "$BASE/trial-balance?${window(tenant)}&branch_id=${tenant.branchId}"

        listOf(second, tenant.branchId, null).forEach { selected ->
            getRaw(tenant, scoped, own, selected).andExpect { status { isOk() } }
            getRaw(tenant, scoped, "$BASE/trial-balance?${window(tenant)}", selected)
                .andExpect { status { isForbidden() } }
        }
    }

    @Test
    fun `a branch-scoped reader loses a branch that is no longer active`() {
        val tenant = tenant("rpt-suspended")
        post(tenant, "10.00")
        val scoped = fx.newUser("rpt-suspended-scoped")
        tenants.grantBranchPermissionsWithViews(
            tenant.organisationId,
            tenant.branchId,
            scoped,
            "accounting_report.view",
        )
        val path = "$BASE/trial-balance?${window(tenant)}&branch_id=${tenant.branchId}"
        get(tenant, scoped, path)

        dsl
            .update(BRANCH)
            .set(BRANCH.STATUS, "SUSPENDED")
            .where(BRANCH.ID.eq(tenant.branchId))
            .execute()

        getRaw(tenant, scoped, path).andExpect {
            status { isForbidden() }
            jsonPath("$.detail") { value("Missing permission: accounting_report.view.") }
        }
        assertEquals("10.000000", get(tenant, tenant.checker, path).text("total_debit"))
    }

    @Test
    fun `the seeded branch manager reads its own branch's reports and nothing wider`() {
        val tenant = tenant("rpt-manager")
        val second = schema.insertBranch(tenant.organisationId, "SECOND")
        post(tenant, "10.00")
        post(tenant.copy(branchId = second), "20.00")
        val manager = fx.newUser("rpt-manager")
        tenants.grantSeededTenantRole(tenant.organisationId, manager, "BRANCH_MANAGER")
        // The seeded role, assigned at its own branch (the fixture's default is tenant-wide).
        val narrowed =
            dsl
                .update(USER_ROLE_ASSIGNMENT)
                .set(USER_ROLE_ASSIGNMENT.SCOPE_TYPE, "BRANCH")
                .set(USER_ROLE_ASSIGNMENT.BRANCH_ID, tenant.branchId)
                .where(USER_ROLE_ASSIGNMENT.ORGANISATION_ID.eq(tenant.organisationId))
                .and(USER_ROLE_ASSIGNMENT.USER_ID.eq(manager))
                .execute()
        assertEquals(1, narrowed, "the manager holds exactly one assignment")

        val own = "branch_id=${tenant.branchId}"
        val balance = get(tenant, manager, "$BASE/trial-balance?${window(tenant)}&$own")
        assertEquals("10.000000", balance.text("total_debit"))
        get(tenant, manager, "$BASE/balance-sheet?as_of=${format(tenant.businessDate)}&$own")
        listOf(
            "$BASE/trial-balance?${window(tenant)}",
            "$BASE/trial-balance?${window(tenant)}&branch_id=$second",
        ).forEach { path ->
            getRaw(tenant, manager, path).andExpect {
                status { isForbidden() }
                jsonPath("$.detail") { value("Missing permission: accounting_report.view.") }
            }
        }
    }

    // ---- helpers --------------------------------------------------------------------------------

    private fun refusedReport(
        tenant: ManualJournalFixture.Tenant,
        path: String,
        status: Int,
        code: String,
    ) {
        val response = getRaw(tenant, tenant.checker, "$BASE/$path").andReturn().response
        assertEquals(status, response.status, "$path: ${response.contentAsString}")
        assertEquals(code, json.readTree(response.contentAsString).text("code"))
    }

    private fun tenant(label: String) = fx.provisionTenant(label, fx.newUser(label))

    /** Moves the tenant's business date to the 3rd of its month so earlier days can be posted. */
    private fun withBusinessDateOnTheThird(
        tenant: ManualJournalFixture.Tenant,
    ): ManualJournalFixture.Tenant {
        val third = tenant.businessDate.withDayOfMonth(3)
        val updated =
            dsl
                .update(BUSINESS_DATE)
                .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, third)
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(tenant.organisationId))
                .execute()
        assertEquals(1, updated, "the tenant has one business-date row")
        return tenant.copy(businessDate = third)
    }

    /** The whole month of the tenant's business date: every day a test posts on. */
    private fun window(tenant: ManualJournalFixture.Tenant): String {
        val month = tenant.businessDate
        return "from=${format(month.withDayOfMonth(1))}&" +
            "to=${format(month.withDayOfMonth(month.lengthOfMonth()))}"
    }

    private fun format(date: LocalDate): String = date.format(DATE)

    private fun line(
        report: JsonNode,
        accountCode: String,
    ): JsonNode = report.get("lines").values().single { it.text("account_code") == accountCode }

    /** Drafts, submits and approves one balanced manual journal and returns the journal's id. */
    private fun post(
        tenant: ManualJournalFixture.Tenant,
        amount: String,
        postingDate: LocalDate? = null,
    ): UUID {
        val draft =
            if (postingDate == null) {
                fx.create(tenant, tenant.maker, amount)
            } else {
                fx.inContext(tenant, tenant.maker) {
                    manual.create(
                        CreateManualJournalCommand(
                            fx.context(tenant, tenant.maker),
                            fx.content(tenant, amount).copy(postingDate = postingDate),
                        ),
                    )
                }
            }
        fx.submit(tenant, tenant.maker, draft.id)
        val response =
            mockMvc
                .post("${ApiPaths.ACCOUNTING_MANUAL_JOURNALS}/${draft.id}/approve") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"reason":"Reviewed"}"""
                    with(
                        authentication(
                            token(
                                tenant,
                                tenant.checker,
                                tenant.branchId,
                                setOf("journal.approve", "journal.view"),
                            ),
                        ),
                    )
                }.andReturn()
                .response
        assertEquals(200, response.status, response.contentAsString)
        return UUID.fromString(json.readTree(response.contentAsString).text("journal_entry_id"))
    }

    private fun getRaw(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID,
        path: String,
        selectedBranch: UUID? = null,
    ): ResultActionsDsl =
        mockMvc.get(path) {
            val authorities = setOf("accounting_report.view")
            with(authentication(token(tenant, actor, selectedBranch, authorities)))
        }

    private fun get(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID,
        path: String,
    ): JsonNode {
        val response: MockHttpServletResponse = getRaw(tenant, actor, path).andReturn().response
        assertEquals(200, response.status, "$path: ${response.contentAsString}")
        return json.readTree(response.contentAsString)
    }

    private fun token(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID,
        branchId: UUID?,
        authorities: Set<String>,
    ) = AppPrincipalAuthenticationToken(
        AppPrincipal(
            userId = actor,
            keycloakSubject = "user-$actor",
            organisationId = tenant.organisationId,
            membershipId = uuidV7(),
            branchId = branchId,
            email = "$actor@report-api.test",
            fullName = "Report API actor",
            permissions = authorities,
        ),
    )

    /** No fingerprint, no actor or organisation identity may appear in a report body. */
    private fun assertNoInternals(report: JsonNode) {
        val text = report.toString()
        listOf("fingerprint", "organisation_id", "actor_id", "created_by").forEach {
            assertFalse(text.contains(it), "$it must not be exposed: $text")
        }
        assertNotNull(report)
    }

    private fun JsonNode.text(field: String): String = get(field).asString()

    private fun JsonNode.optText(field: String): String? =
        get(field)?.takeUnless { it.isNull }?.asString()

    private companion object {
        const val BASE = ApiPaths.ACCOUNTING_REPORTS
        val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy")
    }
}
