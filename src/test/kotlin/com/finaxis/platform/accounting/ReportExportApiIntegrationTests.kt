package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.manual.CreateManualJournalCommand
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.AccountingAuditScan
import com.finaxis.platform.accounting.support.ForeignCurrencyJournals
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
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
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The trial-balance CSV export over HTTP (#52, ADR 0051, owner decision Q4): the real security
 * chain, the services and PostgreSQL, with fresh tenants and users. The row cap is lowered to two
 * for this context (the two accounts a fixture tenant posts to), so the "too large" case needs only
 * a third account.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@TestPropertySource(
    properties = [
        "finaxis.accounting.report-export-max-rows=2",
        "finaxis.rate-limit.policies.tenant-export.capacity=1000",
        "finaxis.rate-limit.policies.tenant-export.refill-tokens=1000",
    ],
)
@Suppress("TooManyFunctions")
class ReportExportApiIntegrationTests(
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
    fun `the csv rows and amounts are the json trial balance's for the same scope`() {
        val tenant = tenant("exp-match")
        post(tenant, "100.00")
        post(tenant, "25.50")
        val exporter = exporter(tenant, "exp-match-user")

        val scope = window(tenant)
        val report = getJson(tenant, tenant.checker, "$BASE/trial-balance?$scope")
        val response = export(tenant, exporter, "$BASE/trial-balance/export?$scope")

        assertEquals(200, response.status, response.contentAsString)
        assertEquals("text/csv;charset=UTF-8", response.contentType)
        assertEquals("no-store", response.getHeader("Cache-Control"))
        val from = format(tenant.businessDate.withDayOfMonth(1))
        val to = format(tenant.businessDate.withDayOfMonth(tenant.businessDate.lengthOfMonth()))
        assertEquals(
            "attachment; filename=\"trial-balance-$from-$to.csv\"",
            response.getHeader("Content-Disposition"),
        )
        val records = response.contentAsString.split("\r\n")
        assertEquals("", records.last(), "every record, the last included, ends with CRLF")
        val rows = records.dropLast(1)
        assertEquals(
            "account_id,account_code,account_name,account_class,opening_signed," +
                "debit_movement,credit_movement,closing_signed,closing_debit,closing_credit," +
                "account_currency_code,account_currency_opening_signed," +
                "account_currency_debit_movement,account_currency_credit_movement," +
                "account_currency_closing_signed",
            rows.first(),
        )
        val lines = report.get("lines").values().toList()
        assertEquals(lines.size, rows.size - 1)
        lines.forEachIndexed { i, line -> assertCsvRowMatches(line, rows[i + 1].split(",")) }
        assertTrue(rows.any { it.contains(",1010,") && it.contains("-125.500000") })

        val byPeriod =
            export(
                tenant,
                exporter,
                "$BASE/trial-balance/export?fiscal_period_id=${tenant.periodId}",
            )
        assertEquals(200, byPeriod.status)
        assertEquals(response.contentAsString, byPeriod.contentAsString)
    }

    @Test
    fun `a foreign account exports its own-currency figures beside the functional ones`() {
        val tenant = tenant("exp-foreign")
        val usd = schema.insertAccount(tenant.organisationId, "1990", "ASSET", "USD")
        // Two accounts in all, the row cap this context sets: the foreign one and the cash counter.
        ForeignCurrencyJournals(schema).post(
            JournalSchemaFixture.Tenant(
                organisationId = tenant.organisationId,
                branchId = tenant.branchId,
                fiscalPeriodId = tenant.periodId,
                debitAccountId = usd,
                creditAccountId = tenant.cashAccountId,
            ),
            usd,
            "100",
            "129.5",
            tenant.businessDate,
        )
        val exporter = exporter(tenant, "exp-foreign-user")

        val scope = window(tenant)
        val report = getJson(tenant, tenant.checker, "$BASE/trial-balance?$scope")
        val response = export(tenant, exporter, "$BASE/trial-balance/export?$scope")

        assertEquals(200, response.status, response.contentAsString)
        val rows = response.contentAsString.split("\r\n").dropLast(1)
        val lines = report.get("lines").values().toList()
        lines.forEachIndexed { i, line -> assertCsvRowMatches(line, rows[i + 1].split(",")) }
        val foreign = rows.single { it.contains(",1990,") }.split(",")
        assertEquals("USD", foreign[10])
        assertEquals(0, BigDecimal("12950").compareTo(BigDecimal(foreign[7])))
        assertEquals(0, BigDecimal("100").compareTo(BigDecimal(foreign[14])))
        assertEquals("KES", report.text("functional_currency_code"))
    }

    private fun assertCsvRowMatches(
        line: JsonNode,
        cells: List<String>,
    ) {
        assertEquals(line.text("account_id"), cells[0])
        assertEquals(line.text("account_code"), cells[1])
        assertEquals(line.text("account_name"), cells[2])
        assertEquals(line.text("account_class"), cells[3])
        listOf(
            "opening_signed",
            "debit_movement",
            "credit_movement",
            "closing_signed",
            "closing_debit",
            "closing_credit",
        ).forEachIndexed { j, field -> assertEquals(line.text(field), cells[4 + j], field) }
        listOf(
            "account_currency_code",
            "account_currency_opening_signed",
            "account_currency_debit_movement",
            "account_currency_credit_movement",
            "account_currency_closing_signed",
        ).forEachIndexed { j, field -> assertEquals(line.text(field), cells[10 + j], field) }
    }

    @Test
    fun `the export needs its own permission, named, and the view it implies`() {
        val tenant = tenant("exp-perm")
        post(tenant, "10.00")
        val viewOnly = fx.newUser("exp-perm-view")
        tenants.grantTenantPermissionsWithViews(
            tenant.organisationId,
            viewOnly,
            "accounting_report.view",
        )
        val exportOnly = fx.newUser("exp-perm-export")
        tenants.grantTenantPermissionsExactly(
            tenant.organisationId,
            exportOnly,
            "accounting_report.export",
        )
        val path = "$BASE/trial-balance/export?${window(tenant)}"

        // The JSON report is readable by the view-only caller, the export is not.
        assertEquals(
            200,
            getRaw(tenant, viewOnly, "$BASE/trial-balance?${window(tenant)}").status(),
        )
        assertForbidden(tenant, viewOnly, path, "accounting_report.export")
        // The export without the view it implies: the named view.
        assertForbidden(tenant, exportOnly, path, "accounting_report.view")
        // The permission is asked before anything is looked up (the branch, the period).
        assertForbidden(
            tenant,
            viewOnly,
            "$BASE/trial-balance/export?${window(tenant)}&branch_id=${uuidV7()}",
            "accounting_report.export",
        )
        assertEquals(0, exportAuditRows(tenant), "a refusal writes no export row")
        // With its views, the export holder is served.
        assertEquals(200, export(tenant, exporter(tenant, "exp-perm-ok"), path).status)
    }

    @Test
    fun `a branch-scoped export holder exports its own branch only, with one identical 403`() {
        val tenant = tenant("exp-branch")
        val second = schema.insertBranch(tenant.organisationId, "SECOND")
        post(tenant, "10.00")
        post(tenant.copy(branchId = second), "20.00")
        val scoped = fx.newUser("exp-branch-scoped")
        tenants.grantBranchPermissionsWithViews(
            tenant.organisationId,
            tenant.branchId,
            scoped,
            "accounting_report.export",
        )
        val scope = window(tenant)

        val own =
            export(tenant, scoped, "$BASE/trial-balance/export?$scope&branch_id=${tenant.branchId}")
        assertEquals(200, own.status, own.contentAsString)
        assertTrue(own.contentAsString.contains(",5010,"))
        assertTrue(own.contentAsString.contains("10.000000"), "the branch's own amount")
        assertFalse(
            own.contentAsString.contains("20.000000"),
            "another branch's amounts are absent",
        )

        val refusals =
            listOf(
                "$BASE/trial-balance/export?$scope",
                "$BASE/trial-balance/export?$scope&branch_id=$second",
                "$BASE/trial-balance/export?$scope&branch_id=${uuidV7()}",
                "$BASE/trial-balance/export?fiscal_period_id=${tenant.periodId}",
            ).map { path ->
                val response = getRaw(tenant, scoped, path).andReturn().response
                assertEquals(403, response.status, "$path: ${response.contentAsString}")
                json.readTree(response.contentAsString).let { it.text("code") to it.text("detail") }
            }.toSet()
        assertEquals(
            setOf("forbidden" to "Missing permission: accounting_report.export."),
            refusals,
        )
    }

    @Test
    fun `more rows than the cap is a 400 with no csv and one failure audit row`() {
        val tenant = tenant("exp-big")
        val third = fx.manualAccount(tenant.organisationId, "2010", "LIABILITY")
        post(tenant, "10.00")
        post(tenant, "5.00", debitAccount = third)
        val exporter = exporter(tenant, "exp-big-user")

        val response = export(tenant, exporter, "$BASE/trial-balance/export?${window(tenant)}")

        assertEquals(400, response.status, response.contentAsString)
        assertEquals(
            PostingErrorCodes.REPORT_EXPORT_TOO_LARGE,
            json.readTree(response.contentAsString).text("code"),
        )
        assertTrue(response.contentType!!.startsWith("application/problem+json"))
        assertFalse(response.contentAsString.contains("account_id,account_code"), "no csv rows")
        assertFalse(response.contentAsString.contains("1010"), "no account appears in the refusal")
        val rows =
            dsl
                .select(AUDIT_EVENT.OUTCOME, AUDIT_EVENT.METADATA_JSONB)
                .from(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.organisationId))
                .and(AUDIT_EVENT.ACTION.eq("accounting_report.export"))
                .fetch()
        assertEquals(1, rows.size, "exactly one row, committed despite the 400")
        assertEquals("FAILURE", rows[0].get(AUDIT_EVENT.OUTCOME))
        val metadata = json.readTree(rows[0].get(AUDIT_EVENT.METADATA_JSONB)!!.data())
        assertEquals(3, metadata.get("lineCount").asInt())
        AccountingAuditScan.assertCarriesNoFreeText(dsl, tenant.organisationId)
        // Narrowing to one branch-less account set is the caller's remedy: the JSON report works.
        assertEquals(
            200,
            getRaw(tenant, tenant.checker, "$BASE/trial-balance?${window(tenant)}").status(),
        )
    }

    @Test
    fun `a text cell that would run as a formula is guarded and a comma is quoted`() {
        val tenant = tenant("exp-inject")
        post(tenant, "10.00")
        val formula = "=HYPERLINK(\"http://evil\",\"x\")"
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.ACCOUNT_NAME, formula)
            .where(GL_ACCOUNT.ID.eq(tenant.cashAccountId))
            .execute()
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.ACCOUNT_CODE, "-5010")
            .set(GL_ACCOUNT.ACCOUNT_NAME, "@Rent, office")
            .where(GL_ACCOUNT.ID.eq(tenant.expenseAccountId))
            .execute()

        val body =
            export(
                tenant,
                exporter(tenant, "exp-inject-user"),
                "$BASE/trial-balance/export?${window(tenant)}",
            ).contentAsString

        assertTrue(
            body.contains(",\"'=HYPERLINK(\"\"http://evil\"\",\"\"x\"\")\","),
            "the formula is prefixed and its quotes doubled: $body",
        )
        assertTrue(body.contains(",'-5010,\"'@Rent, office\","), body)
        body.split("\r\n").drop(1).filter { it.isNotEmpty() }.forEach {
            assertFalse(it.startsWith("="), it)
        }
    }

    @Test
    fun `each export writes one allow-listed audit row and never a cell`() {
        val tenant = tenant("exp-audit")
        post(tenant, "10.00")
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.ACCOUNT_NAME, "Secret ledger name")
            .where(GL_ACCOUNT.ID.eq(tenant.cashAccountId))
            .execute()
        val exporter = exporter(tenant, "exp-audit-user")

        assertEquals(
            200,
            export(tenant, exporter, "$BASE/trial-balance/export?${window(tenant)}").status,
        )
        assertEquals(
            200,
            export(
                tenant,
                exporter,
                "$BASE/trial-balance/export?fiscal_period_id=${tenant.periodId}" +
                    "&branch_id=${tenant.branchId}",
            ).status,
        )

        val rows =
            dsl
                .select(
                    AUDIT_EVENT.ACTION,
                    AUDIT_EVENT.ACTOR_USER_ID,
                    AUDIT_EVENT.BRANCH_ID,
                    AUDIT_EVENT.ENTITY_ID,
                    AUDIT_EVENT.SEVERITY,
                    AUDIT_EVENT.METADATA_JSONB,
                ).from(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.organisationId))
                .and(AUDIT_EVENT.ACTION.eq("accounting_report.export"))
                .orderBy(AUDIT_EVENT.ID)
                .fetch()
        assertEquals(2, rows.size)
        val window = json.readTree(rows[0].get(AUDIT_EVENT.METADATA_JSONB)!!.data())
        assertEquals(exporter, rows[0].get(AUDIT_EVENT.ACTOR_USER_ID))
        assertEquals("MEDIUM", rows[0].get(AUDIT_EVENT.SEVERITY))
        assertEquals(tenant.organisationId, rows[0].get(AUDIT_EVENT.ENTITY_ID))
        assertEquals(null, rows[0].get(AUDIT_EVENT.BRANCH_ID))
        assertEquals(
            setOf("fromDate", "endDate", "lineCount"),
            window.propertyNames().toSet(),
        )
        assertEquals(2, window.get("lineCount").asInt())
        assertEquals(tenant.branchId, rows[1].get(AUDIT_EVENT.BRANCH_ID))
        assertEquals(tenant.periodId, rows[1].get(AUDIT_EVENT.ENTITY_ID))
        AccountingAuditScan.assertCarriesNoFreeText(
            dsl,
            tenant.organisationId,
            "Secret ledger name",
        )
    }

    @Test
    fun `a malformed or inconsistent export request is a named 4xx, never a 500`() {
        val tenant = tenant("exp-malformed")
        val exporter = exporter(tenant, "exp-malformed-user")
        val ok = "from=01-01-2027&to=31-01-2027"

        fun refused(
            query: String,
            status: Int,
            code: String,
        ) {
            val response = export(tenant, exporter, "$BASE/trial-balance/export?$query")
            assertEquals(status, response.status, "$query: ${response.contentAsString}")
            assertEquals(code, json.readTree(response.contentAsString).text("code"))
        }
        refused("from=2027-01-01&to=2027-01-31", 400, "invalid_parameter")
        refused("from=31-02-2026&to=01-03-2026", 400, "invalid_parameter")
        refused("$ok&branch_id=not-a-uuid", 400, "invalid_parameter")
        refused("fiscal_period_id=nope", 400, "invalid_parameter")
        refused("", 422, PostingErrorCodes.REPORT_SCOPE_INVALID)
        refused(
            "$ok&fiscal_period_id=${tenant.periodId}",
            422,
            PostingErrorCodes.REPORT_SCOPE_INVALID,
        )
        refused("from=01-01-2027&to=02-01-2028", 422, PostingErrorCodes.REPORT_RANGE_TOO_WIDE)
        refused("from=31-01-2027&to=01-01-2027", 422, PostingErrorCodes.REPORT_RANGE_INVALID)
        refused("fiscal_period_id=${uuidV7()}", 404, PostingErrorCodes.PERIOD_NOT_FOUND)
        refused(
            "$ok&branch_id=${uuidV7()}",
            422,
            PostingErrorCodes.BRANCH_NOT_IN_ORGANISATION,
        )
        assertEquals(0, exportAuditRows(tenant))
    }

    @Test
    fun `the openapi document publishes the export as text csv`() {
        val body =
            mockMvc
                .get("/v3/api-docs")
                .andReturn()
                .response.contentAsString
        val operation =
            json
                .readTree(body)
                .get("paths")
                .get("$BASE/trial-balance/export")
                .get("get")

        assertTrue(
            operation
                .get("responses")
                .get("200")
                .get("content")
                .has("text/csv"),
        )
        assertEquals(
            setOf(
                "fiscal_period_id",
                "from",
                "to",
                "branch_id",
                "exclude_closing_journals",
            ),
            operation
                .get("parameters")
                .values()
                .mapNotNull { it.get("name")?.asString() }
                .toSet(),
        )
        listOf("400", "403", "422", "429").forEach {
            assertTrue(operation.get("responses").has(it), "$it is documented")
        }
    }

    // ---- helpers --------------------------------------------------------------------------------

    private fun assertForbidden(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID,
        path: String,
        code: String,
    ) {
        val response = getRaw(tenant, actor, path).andReturn().response
        assertEquals(403, response.status, "$path: ${response.contentAsString}")
        assertEquals(
            "Missing permission: $code.",
            json.readTree(response.contentAsString).text("detail"),
        )
    }

    private fun exportAuditRows(tenant: ManualJournalFixture.Tenant): Int =
        dsl.fetchCount(
            AUDIT_EVENT,
            AUDIT_EVENT.ORGANISATION_ID
                .eq(tenant.organisationId)
                .and(AUDIT_EVENT.ACTION.eq("accounting_report.export")),
        )

    private fun tenant(label: String) = fx.provisionTenant(label, fx.newUser(label))

    private fun exporter(
        tenant: ManualJournalFixture.Tenant,
        label: String,
    ): UUID =
        fx.newUser(label).also {
            tenants.grantTenantPermissionsWithViews(
                tenant.organisationId,
                it,
                "accounting_report.export",
            )
        }

    private fun window(tenant: ManualJournalFixture.Tenant): String {
        val month = tenant.businessDate
        return "from=${format(month.withDayOfMonth(1))}&" +
            "to=${format(month.withDayOfMonth(month.lengthOfMonth()))}"
    }

    private fun format(date: LocalDate): String = date.format(DATE)

    /** Drafts, submits and approves one balanced manual journal. */
    private fun post(
        tenant: ManualJournalFixture.Tenant,
        amount: String,
        debitAccount: UUID = tenant.expenseAccountId,
    ) {
        val draft =
            fx.inContext(tenant, tenant.maker) {
                manual.create(
                    CreateManualJournalCommand(
                        fx.context(tenant, tenant.maker),
                        fx.content(tenant, amount, debitAccount = debitAccount),
                    ),
                )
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
                                setOf("journal.approve", "journal.view"),
                                tenant.branchId,
                            ),
                        ),
                    )
                }.andReturn()
                .response
        assertEquals(200, response.status, response.contentAsString)
    }

    private fun getRaw(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID,
        path: String,
    ): ResultActionsDsl =
        mockMvc.get(path) {
            with(authentication(token(tenant, actor, setOf("accounting_report.view"))))
        }

    private fun ResultActionsDsl.status(): Int = andReturn().response.status

    private fun export(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID,
        path: String,
    ): MockHttpServletResponse = getRaw(tenant, actor, path).andReturn().response

    private fun getJson(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID,
        path: String,
    ): JsonNode {
        val response = getRaw(tenant, actor, path).andReturn().response
        assertEquals(200, response.status, "$path: ${response.contentAsString}")
        return json.readTree(response.contentAsString)
    }

    private fun token(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID,
        authorities: Set<String>,
        branchId: UUID? = null,
    ) = AppPrincipalAuthenticationToken(
        AppPrincipal(
            userId = actor,
            keycloakSubject = "user-$actor",
            organisationId = tenant.organisationId,
            membershipId = uuidV7(),
            branchId = branchId,
            email = "$actor@report-export.test",
            fullName = "Report export actor",
            permissions = authorities,
        ),
    )

    private fun JsonNode.text(field: String): String = get(field).asString()

    private companion object {
        const val BASE = ApiPaths.ACCOUNTING_REPORTS
        val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy")
    }
}
