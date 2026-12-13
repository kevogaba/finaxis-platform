package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.ForeignCurrencyJournals
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.USER_ROLE_ASSIGNMENT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.security.test.web.servlet.request
    .SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.context.TestConstructor
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The own-currency balance sheet and the account balance route over HTTP (#443, ADR 0053
 * decisions 8 and 9): a foreign line beside its functional amount, a zero-functional line that
 * is still shown, totals and proof unchanged, and the route's permission matrix down to the
 * seeded `BRANCH_MANAGER` (ADR 0051 decision 9).
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class AccountBalanceApiIntegrationTests(
    private val mockMvc: MockMvc,
    private val dsl: DSLContext,
    manual: ManualJournalService,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val fx = ManualJournalFixture(dsl, manual, tenants, schema)
    private val foreign = ForeignCurrencyJournals(schema)
    private val json = JsonMapper.builder().build()

    @Test
    fun `a foreign line sits beside its functional amount and the totals stay functional`() {
        val tenant = tenant("bs-own")
        val usd = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        post(tenant, usd, "100", "129.5")
        val date = tenant.businessDate.toString()

        val sheet = get(tenant, tenant.checker, "$REPORTS/balance-sheet?as_of=${format(date)}")

        assertEquals("KES", sheet.text("functional_currency_code"))
        val line =
            sheet.get("assets").get("lines").values().single {
                it.text("account_code") ==
                    "1020"
            }
        assertEquals("12950.000000", line.text("amount"))
        assertEquals("USD", line.text("account_currency_code"))
        assertEquals("100.000000", line.text("account_currency_signed_amount"))
        assertEquals("100.000000", line.text("account_currency_amount"))
        val counter =
            sheet
                .get("assets")
                .get("lines")
                .values()
                .single { it.text("account_code") == "1010" }
        assertEquals("KES", counter.text("account_currency_code"))
        assertEquals(counter.text("signed_amount"), counter.text("account_currency_signed_amount"))
        assertEquals(0, BigDecimal(sheet.text("total_assets")).signum(), "the journal nets to nil")
        assertTrue(sheet.get("balanced").asBoolean())
    }

    @Test
    fun `a foreign line whose functional balance is zero is still on the balance sheet`() {
        val tenant = tenant("bs-zero")
        val usd = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        post(tenant, usd, "100", "129.5")
        post(tenant, usd, "99.6", "130.02008", direction = "CREDIT", functionalAmount = "12950")

        val sheet =
            get(tenant, tenant.checker, "$REPORTS/balance-sheet?as_of=${format(tenant)}")

        val line =
            sheet.get("assets").get("lines").values().single {
                it.text("account_code") ==
                    "1020"
            }
        assertEquals("0.000000", line.text("signed_amount"))
        assertEquals("0.400000", line.text("account_currency_signed_amount"))
        assertTrue(sheet.get("balanced").asBoolean())
    }

    @Test
    fun `the account balance is both figures as of the business date`() {
        val tenant = tenant("bal-own")
        val usd = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        post(tenant, usd, "100", "129.5")
        post(tenant, usd, "40", "130", direction = "CREDIT")

        val own = get(tenant, tenant.checker, "$ACCOUNTS/$usd/balance")
        assertEquals(usd.toString(), own.text("account_id"))
        assertEquals(format(tenant), own.text("as_of_date"))
        assertEquals("KES", own.text("functional_currency_code"))
        assertEquals("7750.000000", own.text("balance_signed"))
        assertEquals("USD", own.text("account_currency_code"))
        assertEquals("60.000000", own.text("account_currency_balance_signed"))

        val cash = get(tenant, tenant.checker, "$ACCOUNTS/${tenant.cashAccountId}/balance")
        assertEquals("KES", cash.text("account_currency_code"))
        assertEquals(cash.text("balance_signed"), cash.text("account_currency_balance_signed"))
    }

    @Test
    fun `the account balance of one branch counts that branch only`() {
        val tenant = tenant("bal-branch")
        val second = schema.insertBranch(tenant.organisationId, "SECOND")
        val usd = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        post(tenant, usd, "100", "129.5")
        post(tenant, usd, "30", "129.5", branchId = second)

        val whole = get(tenant, tenant.checker, "$ACCOUNTS/$usd/balance")
        val first =
            get(tenant, tenant.checker, "$ACCOUNTS/$usd/balance?branch_id=${tenant.branchId}")
        val other = get(tenant, tenant.checker, "$ACCOUNTS/$usd/balance?branch_id=$second")

        assertEquals("130.000000", whole.text("account_currency_balance_signed"))
        assertEquals("100.000000", first.text("account_currency_balance_signed"))
        assertEquals("30.000000", other.text("account_currency_balance_signed"))
        assertEquals(second.toString(), other.text("branch_id"))
    }

    @Test
    fun `an unknown account is a 404, an unknown branch a 422, for a tenant-wide holder`() {
        val tenant = tenant("bal-unknown")

        refused(tenant, "$ACCOUNTS/${uuidV7()}/balance", 404, "accounting.gl_account_not_found")
        refused(
            tenant,
            "$ACCOUNTS/${tenant.cashAccountId}/balance?branch_id=${uuidV7()}",
            422,
            "accounting.branch_not_in_organisation",
        )
    }

    @Test
    fun `the seeded branch manager reads its own branch and nothing wider, with identical 403s`() {
        val tenant = tenant("bal-manager")
        val second = schema.insertBranch(tenant.organisationId, "SECOND")
        val manager = fx.newUser("bal-manager")
        tenants.grantSeededTenantRole(tenant.organisationId, manager, "BRANCH_MANAGER")
        val narrowed =
            dsl
                .update(USER_ROLE_ASSIGNMENT)
                .set(USER_ROLE_ASSIGNMENT.SCOPE_TYPE, "BRANCH")
                .set(USER_ROLE_ASSIGNMENT.BRANCH_ID, tenant.branchId)
                .where(USER_ROLE_ASSIGNMENT.ORGANISATION_ID.eq(tenant.organisationId))
                .and(USER_ROLE_ASSIGNMENT.USER_ID.eq(manager))
                .execute()
        assertEquals(1, narrowed)
        val account = tenant.cashAccountId

        get(tenant, manager, "$ACCOUNTS/$account/balance?branch_id=${tenant.branchId}")

        val refusals =
            listOf(
                "$ACCOUNTS/$account/balance",
                "$ACCOUNTS/$account/balance?branch_id=$second",
                "$ACCOUNTS/$account/balance?branch_id=${uuidV7()}",
                // An unknown account behind a branch the caller may not see must not be told
                // apart from a known one: the branch is judged first.
                "$ACCOUNTS/${uuidV7()}/balance?branch_id=$second",
                "$ACCOUNTS/${uuidV7()}/balance?branch_id=${tenant.branchId}",
            ).map { path -> getRaw(tenant, manager, path).andReturn().response }
        // The account id is not what the grant is scoped to, so an unknown account behind a
        // permitted branch is a 404; the four refusals about scope are one and the same 403,
        // the whole problem body (status, code, title, detail) apart from its per-request fields.
        val scoped = refusals.take(4)
        assertEquals(listOf(403, 403, 403, 403), scoped.map { it.status })
        assertEquals(1, scoped.map { normalised(it.contentAsString) }.toSet().size)
        assertTrue(
            scoped.first().contentAsString.contains("Missing permission: accounting_report.view."),
        )
        assertEquals(404, refusals.last().status)
    }

    @Test
    fun `another tenant's real account is a 404, as an unknown one is`() {
        val tenant = tenant("bal-cross-a")
        val other = tenant("bal-cross-b")

        refused(
            tenant,
            "$ACCOUNTS/${other.cashAccountId}/balance",
            404,
            "accounting.gl_account_not_found",
        )
        val unknown = getRaw(tenant, tenant.checker, "$ACCOUNTS/${uuidV7()}/balance")
        val crossTenant =
            getRaw(tenant, tenant.checker, "$ACCOUNTS/${other.cashAccountId}/balance")
        assertEquals(
            normalised(unknown.andReturn().response.contentAsString),
            normalised(crossTenant.andReturn().response.contentAsString),
            "another tenant's account reads exactly as an unknown one",
        )
    }

    @Test
    fun `a caller without the view is refused before the account is looked up`() {
        val tenant = tenant("bal-noview-unknown")
        val nobody = fx.newUser("bal-noview-unknown")

        val response = getRaw(tenant, nobody, "$ACCOUNTS/${uuidV7()}/balance").andReturn().response

        assertEquals(403, response.status, "the permission is asked before the account exists")
        assertTrue(response.contentAsString.contains("Missing permission: accounting_report.view."))
    }

    @Test
    fun `a caller without the report view permission is refused by name`() {
        val tenant = tenant("bal-noview")
        val nobody = fx.newUser("bal-noview")

        val response =
            getRaw(tenant, nobody, "$ACCOUNTS/${tenant.cashAccountId}/balance").andReturn().response

        assertEquals(403, response.status)
        assertTrue(response.contentAsString.contains("Missing permission: accounting_report.view."))
    }

    // ---- helpers --------------------------------------------------------------------------------

    private fun tenant(label: String) = fx.provisionTenant(label, fx.newUser(label))

    private fun format(tenant: ManualJournalFixture.Tenant): String =
        format(tenant.businessDate.toString())

    private fun format(isoDate: String): String = isoDate.split("-").let { (y, m, d) -> "$d-$m-$y" }

    /** One journal on [account] (a foreign or functional line) against the tenant's cash. */
    @Suppress("LongParameterList")
    private fun post(
        tenant: ManualJournalFixture.Tenant,
        account: UUID,
        amount: String,
        rate: String,
        direction: String = "DEBIT",
        branchId: UUID = tenant.branchId,
        functionalAmount: String? = null,
    ) {
        foreign.post(
            JournalSchemaFixture.Tenant(
                organisationId = tenant.organisationId,
                branchId = tenant.branchId,
                fiscalPeriodId = tenant.periodId,
                debitAccountId = tenant.expenseAccountId,
                creditAccountId = tenant.cashAccountId,
            ),
            account,
            amount,
            rate,
            tenant.businessDate,
            direction = direction,
            branchId = branchId,
            functionalAmount = functionalAmount,
        )
    }

    private fun refused(
        tenant: ManualJournalFixture.Tenant,
        path: String,
        status: Int,
        code: String,
    ) {
        val response = getRaw(tenant, tenant.checker, path).andReturn().response
        assertEquals(status, response.status, "$path: ${response.contentAsString}")
        assertEquals(code, json.readTree(response.contentAsString).text("code"))
    }

    private fun getRaw(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID,
        path: String,
    ): ResultActionsDsl =
        mockMvc.get(path) {
            with(
                authentication(
                    AppPrincipalAuthenticationToken(
                        AppPrincipal(
                            userId = actor,
                            keycloakSubject = "user-$actor",
                            organisationId = tenant.organisationId,
                            membershipId = uuidV7(),
                            email = "$actor@balance-api.test",
                            fullName = "Balance API actor",
                            permissions = setOf("accounting_report.view"),
                        ),
                    ),
                ),
            )
        }

    private fun get(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID,
        path: String,
    ): JsonNode {
        val response = getRaw(tenant, actor, path).andReturn().response
        assertEquals(200, response.status, "$path: ${response.contentAsString}")
        return json.readTree(response.contentAsString)
    }

    /** A problem body without the fields that differ per request, so two can be compared whole. */
    private fun normalised(body: String): String =
        (json.readTree(body) as ObjectNode)
            .also {
                it.remove("instance")
                it.remove("request_id")
            }.toString()

    private fun JsonNode.text(field: String): String = get(field).asString()

    private companion object {
        const val REPORTS = ApiPaths.ACCOUNTING_REPORTS
        const val ACCOUNTS = ApiPaths.ACCOUNTING_GL_ACCOUNTS
    }
}
