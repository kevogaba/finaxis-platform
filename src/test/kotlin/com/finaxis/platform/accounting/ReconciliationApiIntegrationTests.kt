package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.reconciliation.ReconciliationTolerancePolicy
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.AccountingAuditScan
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.accounting.support.FoundationAtomicityProbes
import com.finaxis.platform.accounting.support.InjectedCommitFailure
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.CONTROL_ACCOUNT_RECONCILIATION_RUN
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_DAILY_BALANCE_REBUILD
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.BeforeEach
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
import org.springframework.transaction.PlatformTransactionManager
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The reconciliation REST surface over HTTP (#52, ADR 0051): a run, a control account's run
 * history, a break's sign-off and the daily-balance rebuild history, through the real security
 * chain, the idempotency filter and `SERIALIZABLE` boundary, the services and PostgreSQL.
 *
 * The sub-ledger is the shared test provider ([FakeSavingsLedger]), whose balance each test sets
 * against a control account with no postings, so the general-ledger side is zero and a non-zero
 * provider balance is a break. Every tenant gets fresh users, never the seeded bootstrap
 * administrator.
 */
@Import(
    PostgresTestConfiguration::class,
    ControlAccountReconciliationTestProviders::class,
)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("TooManyFunctions", "LargeClass", "LongParameterList")
class ReconciliationApiIntegrationTests(
    private val mockMvc: MockMvc,
    private val dsl: DSLContext,
    private val database: IsolatedPostgresDatabase,
    private val savings: FakeSavingsLedger,
    private val tolerances: ReconciliationTolerancePolicy,
    private val readiness: AccountingCloseReadiness,
    private val transactionManager: PlatformTransactionManager,
    manual: ManualJournalService,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val fx = ManualJournalFixture(dsl, manual, tenants, schema)
    private val json = JsonMapper.builder().build()

    /** The provider bean is shared, so one test's balance must not reach the next. */
    @BeforeEach
    fun resetProvider() {
        savings.reset()
    }

    @Test
    fun `a run is a matched or broken evidence row with plain strings and the policy tolerance`() {
        val sc = scenario("recon-run")
        val policy = tolerances.current("KES")

        val matched = run(sc, sc.runner, body(sc)).andReturnCreated()
        assertEquals("MATCHED", matched.text("status"))
        assertEquals("0.000000", matched.text("gl_balance"))
        assertEquals("0.000000", matched.text("subledger_balance"))
        assertEquals(sc.control.toString(), matched.text("account_id"))
        assertEquals("ACCRUED_INTEREST_RECEIVABLE", matched.text("subledger_kind"))
        assertNull(matched.optText("branch_id"))

        savings.balance = BigDecimal("5.00")
        val broken = run(sc, sc.runner, body(sc)).andReturnCreated()
        assertEquals("BREAK", broken.text("status"))
        assertEquals("0.000000", broken.text("gl_balance"))
        assertEquals("5.000000", broken.text("subledger_balance"))
        assertEquals(0, BigDecimal("5").compareTo(BigDecimal(broken.text("difference")).abs()))
        listOf("gl_balance", "subledger_balance", "difference", "tolerance").forEach {
            assertTrue(broken.node(it).isString, "$it is a JSON string, never a number")
        }
        // The tolerance is the deployment's policy, reported and never chosen by the caller.
        assertEquals(policy.amount.toPlainString(), broken.text("tolerance"))
        assertEquals(policy.source.name, broken.text("tolerance_source"))
        assertEquals(sc.runner.toString(), broken.text("run_by"))
        assertEquals("savings-fake", broken.text("provider"))
        assertEquals(2L, broken.node("position_count").asLong())
        assertTrue(broken.text("snapshot_id").isNotBlank())
        assertEquals("SAV-0002", broken.node("detail").get("newestPosition").asString())
        listOf("positionCount", "snapshotId", "toleranceSource").forEach {
            assertFalse(broken.node("detail").has(it), "$it is a typed field, not provider detail")
        }
        assertEquals(
            "serializable",
            savings.observedIsolation,
            "the run joined the boundary's SERIALIZABLE transaction",
        )
        assertEquals(sc.tenant.businessDate, savings.lastQuery?.asOfDate)
        assertNull(savings.lastQuery?.branchId, "no branch_id proves the whole tenant")
        assertEquals(2, runRows(sc))

        val first = runs(sc, sc.runner, "size=1")
        assertEquals(listOf(broken.text("id")), first.node("items").values().map { it.text("id") })
        assertEquals(broken.text("id"), first.text("next_cursor"))
        assertEquals(1, first.node("page_size").asInt())
        val second = runs(sc, sc.runner, "size=1&cursor=${first.text("next_cursor")}")
        assertEquals(
            listOf(matched.text("id")),
            second.node("items").values().map { it.text("id") },
        )
        val last = runs(sc, sc.runner, "size=5")
        assertTrue(last.node("next_cursor").isNull)
        assertEquals(2, last.node("items").size())
    }

    @Test
    fun `provider decimals in detail are exact JSON strings in the run and the list`() {
        val sc = scenario("recon-decimals")
        savings.balance = BigDecimal("1.00")
        savings.detail =
            mapOf(
                "smallRate" to BigDecimal("0.10"),
                "largeBalance" to BigDecimal("12345678901234567.123456"),
            )

        val created = run(sc, sc.runner, body(sc)).andReturnCreated()
        val listed = runs(sc, sc.runner, "size=5")

        listOf(
            created.node("detail"),
            listed
                .node("items")
                .values()
                .first()
                .get("detail"),
        ).forEach { detail ->
            assertTrue(detail.get("smallRate").isString)
            assertEquals("0.10", detail.get("smallRate").asString())
            assertTrue(detail.get("largeBalance").isString)
            assertEquals("12345678901234567.123456", detail.get("largeBalance").asString())
        }
    }

    @Test
    fun `a branch run is its own scope, and a tenant-wide match does not clear its break`() {
        val sc = scenario("recon-scope")
        savings.balance = BigDecimal("7.00")

        val branchBreak =
            run(sc, sc.runner, body(sc, branchId = sc.tenant.branchId)).andReturnCreated()
        assertEquals("BREAK", branchBreak.text("status"))
        assertEquals(sc.tenant.branchId.toString(), branchBreak.text("branch_id"))
        assertEquals(sc.tenant.branchId, savings.lastQuery?.branchId)
        assertEquals(1L, readiness.snapshot(sc.tenant.organisationId).latestBreakRuns)

        savings.balance = BigDecimal.ZERO
        val tenantWide = run(sc, sc.runner, body(sc)).andReturnCreated()
        assertEquals("MATCHED", tenantWide.text("status"))
        assertEquals(
            1L,
            readiness.snapshot(sc.tenant.organisationId).latestBreakRuns,
            "a run of another scope never clears the branch's break",
        )

        resolve(sc, sc.resolver, branchBreak.text("id"), """{"reason":"Investigated"}""")
            .andExpect { status { isOk() } }
        assertEquals(0L, readiness.snapshot(sc.tenant.organisationId).latestBreakRuns)

        val unknownBranch = run(sc, sc.runner, body(sc, branchId = uuidV7())).andReturn().response
        assertRefused(unknownBranch, 422, PostingErrorCodes.BRANCH_NOT_IN_ORGANISATION)
        assertEquals(2, runRows(sc), "a refused run records no evidence")
    }

    @Test
    fun `a body naming a tolerance, an identity or another field is refused, writing nothing`() {
        val sc = scenario("recon-contract")
        savings.balance = BigDecimal("1.00")
        val date = format(sc.tenant.businessDate)

        listOf(
            "tolerance",
            "tolerance_amount",
            "actor_id",
            "organisation_id",
            "requested_by",
            "run_by",
            "status",
        ).forEach { field ->
            val response =
                run(sc, sc.runner, """{"as_of_date":"$date","$field":"1"}""").andReturn().response
            assertRefused(response, 400, "invalid_json")
        }
        assertEquals(0, runRows(sc))

        val broken = run(sc, sc.runner, body(sc)).andReturnCreated()
        listOf("tolerance", "actor_id", "resolved_by", "status").forEach { field ->
            val response =
                resolve(sc, sc.resolver, broken.text("id"), """{"reason":"r","$field":"1"}""")
                    .andReturn()
                    .response
            assertRefused(response, 400, "invalid_json")
        }
        assertEquals("BREAK", statusOf(broken.text("id")))
    }

    @Test
    fun `a break is resolved once by a different person and the run history shows it`() {
        val sc = scenario("recon-resolve")
        savings.balance = BigDecimal("12.50")
        val broken = run(sc, sc.runner, body(sc)).andReturnCreated()
        val id = broken.text("id")
        assertEquals(1L, readiness.snapshot(sc.tenant.organisationId).latestBreakRuns)

        val own =
            resolve(
                sc,
                sc.runner,
                id,
                """{"reason":"Fixed it myself"}""",
            ).andReturn().response
        assertRefused(own, 403, PostingErrorCodes.RECONCILIATION_SELF_RESOLUTION)
        assertEquals("BREAK", statusOf(id))
        assertEquals(listOf(PostingErrorCodes.RECONCILIATION_SELF_RESOLUTION), deniedCodes(sc))

        val resolved =
            resolve(sc, sc.resolver, id, """{"reason":"Posted the missing deposit"}""")
                .andExpect { status { isOk() } }
                .andReturn()
                .response
                .let { ApiResult(json.readTree(it.contentAsString)) }
        assertEquals("RESOLVED", resolved.text("status"))
        assertEquals(sc.resolver.toString(), resolved.text("resolved_by"))
        assertEquals("Posted the missing deposit", resolved.text("resolution_reason"))
        assertNotNull(resolved.optText("resolved_at"))
        assertEquals(sc.runner.toString(), resolved.text("run_by"))
        assertEquals(0L, readiness.snapshot(sc.tenant.organisationId).latestBreakRuns)

        val again = resolve(sc, sc.resolver, id, """{"reason":"Again"}""").andReturn().response
        assertRefused(again, 409, PostingErrorCodes.RECONCILIATION_NOT_A_BREAK)

        val listed = runs(sc, sc.runner, "").node("items").get(0)
        assertEquals("RESOLVED", listed.text("status"))
        assertEquals(
            1,
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID
                    .eq(sc.tenant.organisationId)
                    .and(AUDIT_EVENT.ACTION.eq(AccountingAuditActions.RECONCILIATION_RESOLVE))
                    .and(AUDIT_EVENT.OUTCOME.eq("SUCCESS"))
                    .and(AUDIT_EVENT.SEVERITY.eq("CRITICAL")),
            ),
        )
        AccountingAuditScan.assertCarriesNoFreeText(
            dsl,
            sc.tenant.organisationId,
            "Posted the missing deposit",
            "Fixed it myself",
            "12.500000",
        )
    }

    @Test
    fun `a sign-off without a reason or with an over-long one is refused and recorded DENIED`() {
        val sc = scenario("recon-reasons")
        savings.balance = BigDecimal("3.00")
        val id = run(sc, sc.runner, body(sc)).andReturnCreated().text("id")

        listOf(
            resolve(sc, sc.resolver, id, null) to PostingErrorCodes.RECONCILIATION_REASON_REQUIRED,
            resolve(sc, sc.resolver, id, "{}") to PostingErrorCodes.RECONCILIATION_REASON_REQUIRED,
            resolve(sc, sc.resolver, id, """{"reason":"   "}""") to
                PostingErrorCodes.RECONCILIATION_REASON_REQUIRED,
            resolve(sc, sc.resolver, id, """{"reason":"${"x".repeat(TOO_LONG)}"}""") to
                PostingErrorCodes.REASON_TOO_LONG,
        ).forEach { (attempt, code) -> assertRefused(attempt.andReturn().response, 422, code) }

        assertEquals("BREAK", statusOf(id))
        assertEquals(
            List(3) { PostingErrorCodes.RECONCILIATION_REASON_REQUIRED } +
                PostingErrorCodes.REASON_TOO_LONG,
            deniedCodes(sc),
        )
        AccountingAuditScan.assertCarriesNoFreeText(
            dsl,
            sc.tenant.organisationId,
            "x".repeat(TOO_LONG),
        )
    }

    @Test
    fun `a run and a sign-off replayed on their key apply once`() {
        val sc = scenario("recon-replay")
        savings.balance = BigDecimal("9.00")
        val runKey = uuidV7().toString()

        val created = run(sc, sc.runner, body(sc), runKey).andReturn().response
        assertEquals(201, created.status)
        val replay = run(sc, sc.runner, body(sc), runKey).andReturn().response
        assertEquals(201, replay.status)
        assertEquals("true", replay.getHeader(REPLAYED))
        assertNull(created.getHeader(REPLAYED))
        assertEquals(created.contentAsString, replay.contentAsString)
        assertEquals(1, runRows(sc), "a replayed key records no second run")

        val id = ApiResult(json.readTree(created.contentAsString)).text("id")
        val resolveKey = uuidV7().toString()
        val resolved =
            resolve(sc, sc.resolver, id, """{"reason":"Corrected"}""", resolveKey)
                .andReturn()
                .response
        assertEquals(200, resolved.status)
        val resolvedReplay =
            resolve(sc, sc.resolver, id, """{"reason":"Corrected"}""", resolveKey)
                .andReturn()
                .response
        assertEquals(200, resolvedReplay.status)
        assertEquals("true", resolvedReplay.getHeader(REPLAYED))
        assertEquals(resolved.contentAsString, resolvedReplay.contentAsString)
        assertEquals(
            1,
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID
                    .eq(sc.tenant.organisationId)
                    .and(AUDIT_EVENT.ACTION.eq(AccountingAuditActions.RECONCILIATION_RESOLVE))
                    .and(AUDIT_EVENT.OUTCOME.eq("SUCCESS")),
            ),
            "the sign-off is audited once",
        )
    }

    @Test
    fun `an HTTP run that fails at commit leaves none of its effects, key included`() {
        val sc = scenario("recon-atomic")
        savings.balance = BigDecimal("4.00")
        val harness =
            FinancialTransactionAtomicityFixture(
                dsl,
                transactionManager,
                listOf(
                    FoundationAtomicityProbes.idempotencyRecordRows(sc.tenant.organisationId),
                    FoundationAtomicityProbes.reconciliationRunRows(sc.tenant.organisationId),
                ),
            )
        val before = harness.snapshot()
        val key = uuidV7().toString()

        val failed =
            InjectedCommitFailure
                .install(
                    owner = database.ownerDataSource,
                    table = "control_account_reconciliation_run",
                    whenSql = "NEW.organisation_id = '${sc.tenant.organisationId}'",
                ).use { run(sc, sc.runner, body(sc), key).andReturn().response }

        assertEquals(500, failed.status, "the planted commit failure, not an earlier refusal")
        assertEquals(before, harness.snapshot(), "the evidence row and the key rolled back")

        val retried = run(sc, sc.runner, body(sc), key).andReturn().response
        assertEquals(201, retried.status, "the key was not left stuck")
        assertNull(retried.getHeader(REPLAYED))
        val after = harness.snapshot()
        assertTrue(
            before.all { (probe, value) -> after.getValue(probe) == value + 1 },
            "every probe advanced by exactly one on the one run: $before -> $after",
        )
    }

    @Test
    fun `every missing permission is a named 403 and writes nothing`() {
        val sc = scenario("recon-403")
        savings.balance = BigDecimal("2.00")
        val broken = run(sc, sc.runner, body(sc)).andReturnCreated()
        val id = broken.text("id")
        val org = sc.tenant.organisationId
        val viewer = narrow(sc, "reconciliation.view")
        val runnerOnly = narrow(sc, "reconciliation.run")
        val noView = exactly(sc, "reconciliation.run")
        val rows = runRows(sc)

        assertForbidden(run(sc, viewer, body(sc)).andReturn().response, "reconciliation.run")
        assertForbidden(run(sc, noView, body(sc)).andReturn().response, "reconciliation.view")
        assertForbidden(
            resolve(sc, runnerOnly, id, """{"reason":"x"}""").andReturn().response,
            "reconciliation.resolve",
        )
        assertForbidden(
            getRaw(sc, noView, runsPath(sc.control)).andReturn().response,
            "reconciliation.view",
        )
        assertForbidden(
            getRaw(
                sc,
                noView,
                "${ApiPaths.ACCOUNTING_DAILY_BALANCE_REBUILDS}?account_id=${sc.control}",
            ).andReturn()
                .response,
            "reconciliation.view",
        )
        assertEquals(rows, runRows(sc))
        assertEquals("BREAK", statusOf(id))
        assertEquals(1L, readiness.snapshot(org).latestBreakRuns)
        assertEquals(
            200,
            getRaw(sc, viewer, runsPath(sc.control)).andReturn().response.status,
            "the view alone reads the history",
        )
    }

    @Test
    fun `another tenant, a plain account, a future date and the platform context are refused`() {
        val sc = scenario("recon-iso-a")
        val other = scenario("recon-iso-b")
        savings.balance = BigDecimal("6.00")
        val broken = run(sc, sc.runner, body(sc)).andReturnCreated()
        val id = broken.text("id")

        assertRefused(
            run(other, other.runner, body(other), account = sc.control).andReturn().response,
            404,
            PostingErrorCodes.GL_ACCOUNT_NOT_FOUND,
        )
        assertRefused(
            getRaw(other, other.runner, runsPath(sc.control)).andReturn().response,
            404,
            PostingErrorCodes.GL_ACCOUNT_NOT_FOUND,
        )
        assertRefused(
            resolve(other, other.resolver, id, """{"reason":"Not mine"}""").andReturn().response,
            404,
            PostingErrorCodes.RECONCILIATION_RUN_NOT_FOUND,
        )
        assertEquals("BREAK", statusOf(id))
        assertEquals(0, runRows(other))

        assertRefused(
            run(sc, sc.runner, body(sc), account = sc.cash).andReturn().response,
            422,
            PostingErrorCodes.NOT_A_CONTROL_ACCOUNT,
        )
        assertRefused(
            getRaw(sc, sc.runner, runsPath(sc.cash)).andReturn().response,
            422,
            PostingErrorCodes.NOT_A_CONTROL_ACCOUNT,
        )
        assertRefused(
            run(sc, sc.runner, body(sc, date = sc.tenant.businessDate.plusDays(1)))
                .andReturn()
                .response,
            422,
            PostingErrorCodes.RECONCILIATION_DATE_IN_FUTURE,
        )
        assertEquals(1, runRows(sc))

        val platform = sc.copy(tenant = sc.tenant.copy(organisationId = PlatformOrganisation.ID))
        listOf(
            run(platform, sc.runner, body(sc)),
            resolve(platform, sc.resolver, id, """{"reason":"x"}"""),
            getRaw(platform, sc.runner, runsPath(sc.control)),
            getRaw(
                platform,
                sc.runner,
                "${ApiPaths.ACCOUNTING_DAILY_BALANCE_REBUILDS}?account_id=${sc.control}",
            ),
        ).forEach { assertRefused(it.andReturn().response, 403, "tenant_context_required") }
    }

    @Test
    fun `the rebuild history pages an account's evidence, newest first, within its tenant`() {
        val sc = scenario("recon-history")
        val other = scenario("recon-history-other")
        listOf("first", "second", "third").forEachIndexed { index, reason ->
            insertRebuild(sc, reason, index)
        }
        insertRebuild(other, "elsewhere", 0)
        val path = "${ApiPaths.ACCOUNTING_DAILY_BALANCE_REBUILDS}?account_id=${sc.control}"

        val first = ApiResult(getOk(sc, sc.runner, "$path&size=2"))
        assertEquals(
            listOf("third", "second"),
            first.node("items").values().map { it.text("reason") },
        )
        assertEquals(3L, first.node("page").get("total_items").asLong())
        assertEquals(sc.control.toString(), first.node("items").get(0).text("account_id"))
        assertEquals(sc.runner.toString(), first.node("items").get(0).text("actor_id"))
        assertEquals(
            listOf("first"),
            ApiResult(getOk(sc, sc.runner, "$path&size=2&page=1"))
                .node("items")
                .values()
                .map { it.text("reason") },
        )
        assertEquals(
            0,
            ApiResult(getOk(other, other.runner, path)).node("items").size(),
            "another tenant's evidence is not read through this account id",
        )
    }

    @Test
    fun `malformed input is a named 4xx on every route, never a 500`() {
        val sc = scenario("recon-malformed")
        val runPath = "${ApiPaths.ACCOUNTING_CONTROL_ACCOUNTS}/${sc.control}/reconciliation-runs"
        val history = ApiPaths.ACCOUNTING_DAILY_BALANCE_REBUILDS
        val posts =
            listOf(
                "${ApiPaths.ACCOUNTING_CONTROL_ACCOUNTS}/not-a-uuid/reconciliation-runs" to
                    body(sc),
                runPath to """{}""",
                runPath to """{"as_of_date":"2027-01-31"}""",
                runPath to """{"as_of_date":"31-02-2027"}""",
                runPath to """{"as_of_date":"31-01-2027","branch_id":"x"}""",
                runPath to """[]""",
                runPath to "not json",
                "${ApiPaths.ACCOUNTING_RECONCILIATION_RUNS}/not-a-uuid/resolve" to
                    """{"reason":"x"}""",
                "${ApiPaths.ACCOUNTING_RECONCILIATION_RUNS}/${uuidV7()}/resolve" to "[]",
            )
        posts.forEach { (path, content) ->
            val response = postRaw(sc, sc.runner, path, content).andReturn().response
            assertTrue(response.status in 400..499, "$path <$content>: ${response.status}")
        }
        listOf(
            "${runsPath(sc.control)}?cursor=nonsense",
            "${runsPath(sc.control)}?cursor=1-1-1-1-1",
            "${runsPath(sc.control)}?size=0",
            "${runsPath(sc.control)}?size=101",
            "${runsPath(sc.control)}?size=x",
            "${ApiPaths.ACCOUNTING_CONTROL_ACCOUNTS}/nope/reconciliation-runs",
            history,
            "$history?account_id=nope",
            "$history?account_id=${sc.control}&page=-1",
            "$history?account_id=${sc.control}&page=x",
            "$history?account_id=${sc.control}&size=0",
            "$history?account_id=${sc.control}&size=101",
        ).forEach { path ->
            val response = getRaw(sc, sc.runner, path).andReturn().response
            assertEquals(400, response.status, "$path: ${response.contentAsString}")
        }
        assertEquals(0, runRows(sc))
    }

    // ---- helpers ----------------------------------------------------------------------------

    private data class Scenario(
        val tenant: ManualJournalFixture.Tenant,
        val control: UUID,
        val cash: UUID,
        val runner: UUID,
        val resolver: UUID,
    )

    /** A tenant with a control account, a plain one, and two distinct administrators. */
    private fun scenario(label: String): Scenario {
        val tenant = fx.provisionTenant(label, fx.newUser(label))
        return Scenario(
            tenant = tenant,
            control =
                schema.insertControlAccount(
                    tenant.organisationId,
                    "2100",
                    "LIABILITY",
                    ControlSubledgerKind.ACCRUED_INTEREST_RECEIVABLE,
                ),
            cash = tenant.cashAccountId,
            runner = fx.newAdministrator(tenant, "$label-runner"),
            resolver = fx.newAdministrator(tenant, "$label-resolver"),
        )
    }

    /** A member holding [codes] and the views they imply, not a tenant administrator. */
    private fun narrow(
        sc: Scenario,
        vararg codes: String,
    ): UUID =
        member {
            tenants.grantTenantPermissionsWithViews(sc.tenant.organisationId, it, *codes)
        }

    /** A member holding exactly [codes]: no view comes with them. */
    private fun exactly(
        sc: Scenario,
        vararg codes: String,
    ): UUID = member { tenants.grantTenantPermissionsExactly(sc.tenant.organisationId, it, *codes) }

    private fun member(grant: (UUID) -> Unit): UUID {
        val user = fx.newUser("recon-member")
        grant(user)
        return user
    }

    private fun insertRebuild(
        sc: Scenario,
        reason: String,
        minutesAgo: Int,
    ) {
        val at = OffsetDateTime.now().minusMinutes((10 - minutesAgo).toLong())
        dsl
            .insertInto(GL_ACCOUNT_DAILY_BALANCE_REBUILD)
            .set(GL_ACCOUNT_DAILY_BALANCE_REBUILD.ORGANISATION_ID, sc.tenant.organisationId)
            .set(GL_ACCOUNT_DAILY_BALANCE_REBUILD.GL_ACCOUNT_ID, sc.control)
            .set(GL_ACCOUNT_DAILY_BALANCE_REBUILD.FROM_DATE, sc.tenant.businessDate.minusDays(5))
            .set(GL_ACCOUNT_DAILY_BALANCE_REBUILD.REASON, reason)
            .set(GL_ACCOUNT_DAILY_BALANCE_REBUILD.SERIES_REBUILT, 1)
            .set(GL_ACCOUNT_DAILY_BALANCE_REBUILD.BUILT_FOR_BUSINESS_DATE, sc.tenant.businessDate)
            .set(GL_ACCOUNT_DAILY_BALANCE_REBUILD.CREATED_AT, at)
            .set(GL_ACCOUNT_DAILY_BALANCE_REBUILD.CREATED_BY, sc.runner)
            .execute()
    }

    private fun body(
        sc: Scenario,
        date: LocalDate = sc.tenant.businessDate,
        branchId: UUID? = null,
    ): String =
        buildString {
            append("""{"as_of_date":"${format(date)}"""")
            branchId?.let { append(""","branch_id":"$it"""") }
            append("}")
        }

    private fun format(date: LocalDate): String = date.format(DATE)

    private fun runsPath(account: UUID) =
        "${ApiPaths.ACCOUNTING_CONTROL_ACCOUNTS}/$account/reconciliation-runs"

    private fun runRows(sc: Scenario): Int =
        dsl.fetchCount(
            CONTROL_ACCOUNT_RECONCILIATION_RUN,
            CONTROL_ACCOUNT_RECONCILIATION_RUN.ORGANISATION_ID.eq(sc.tenant.organisationId),
        )

    private fun statusOf(runId: String): String? =
        dsl
            .select(CONTROL_ACCOUNT_RECONCILIATION_RUN.STATUS)
            .from(CONTROL_ACCOUNT_RECONCILIATION_RUN)
            .where(CONTROL_ACCOUNT_RECONCILIATION_RUN.ID.eq(UUID.fromString(runId)))
            .fetchOne(CONTROL_ACCOUNT_RECONCILIATION_RUN.STATUS)

    /** The refusal codes of the tenant's `DENIED` sign-off rows, oldest first. */
    private fun deniedCodes(sc: Scenario): List<String> =
        dsl
            .select(AUDIT_EVENT.METADATA_JSONB)
            .from(AUDIT_EVENT)
            .where(AUDIT_EVENT.ORGANISATION_ID.eq(sc.tenant.organisationId))
            .and(AUDIT_EVENT.ACTION.eq(AccountingAuditActions.RECONCILIATION_RESOLVE))
            .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
            .orderBy(AUDIT_EVENT.EVENT_TIME.asc(), AUDIT_EVENT.ID.asc())
            .fetch { json.readTree(it.value1()!!.data()).get("refusalCode").asString() }

    private fun run(
        sc: Scenario,
        actor: UUID,
        body: String,
        key: String = uuidV7().toString(),
        account: UUID = sc.control,
    ) = postRaw(
        sc,
        actor,
        "${ApiPaths.ACCOUNTING_CONTROL_ACCOUNTS}/$account/reconciliation-runs",
        body,
        key,
    )

    private fun resolve(
        sc: Scenario,
        actor: UUID,
        runId: String,
        body: String?,
        key: String = uuidV7().toString(),
    ) = postRaw(sc, actor, "${ApiPaths.ACCOUNTING_RECONCILIATION_RUNS}/$runId/resolve", body, key)

    private fun postRaw(
        sc: Scenario,
        actor: UUID,
        path: String,
        body: String?,
        key: String = uuidV7().toString(),
    ) = mockMvc.post(path) {
        header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, key)
        if (body != null) {
            contentType = MediaType.APPLICATION_JSON
            content = body
        }
        with(authentication(token(sc, actor)))
    }

    private fun getRaw(
        sc: Scenario,
        actor: UUID,
        path: String,
    ) = mockMvc.get(path) { with(authentication(token(sc, actor))) }

    private fun getOk(
        sc: Scenario,
        actor: UUID,
        path: String,
    ): JsonNode {
        val response = getRaw(sc, actor, path).andReturn().response
        assertEquals(200, response.status, "$path: ${response.contentAsString}")
        return json.readTree(response.contentAsString)
    }

    private fun runs(
        sc: Scenario,
        actor: UUID,
        query: String,
    ) = ApiResult(getOk(sc, actor, "${runsPath(sc.control)}?$query"))

    private fun ResultActionsDsl.andReturnCreated(): ApiResult {
        val response = andReturn().response
        assertEquals(201, response.status, response.contentAsString)
        return ApiResult(json.readTree(response.contentAsString))
    }

    private fun assertRefused(
        response: MockHttpServletResponse,
        status: Int,
        code: String,
    ) {
        assertEquals(status, response.status, response.contentAsString)
        assertEquals(code, json.readTree(response.contentAsString).get("code").asString())
    }

    private fun assertForbidden(
        response: MockHttpServletResponse,
        permission: String,
    ) {
        assertEquals(403, response.status, response.contentAsString)
        assertEquals(
            "Missing permission: $permission.",
            json.readTree(response.contentAsString).get("detail").asString(),
        )
    }

    /** The token carries every reconciliation authority; what a caller may do is the database's. */
    private fun token(
        sc: Scenario,
        actor: UUID,
    ) = AppPrincipalAuthenticationToken(
        AppPrincipal(
            userId = actor,
            keycloakSubject = "user-$actor",
            organisationId = sc.tenant.organisationId,
            membershipId = uuidV7(),
            branchId = null,
            email = "$actor@reconciliation-api.test",
            fullName = "Reconciliation API actor",
            permissions = AUTHORITIES,
        ),
    )

    private class ApiResult(
        val root: JsonNode,
    ) {
        fun node(field: String): JsonNode = root.get(field)

        fun text(field: String): String = root.get(field).asString()

        fun optText(field: String): String? = root.get(field)?.takeUnless { it.isNull }?.asString()
    }

    private fun JsonNode.text(field: String): String = get(field).asString()

    private companion object {
        const val REPLAYED = IdempotencyKeyFilter.IDEMPOTENCY_REPLAYED_HEADER
        const val TOO_LONG = 501
        val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy")
        val AUTHORITIES =
            setOf("reconciliation.view", "reconciliation.run", "reconciliation.resolve")
    }
}
