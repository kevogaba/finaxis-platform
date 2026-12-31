package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.rates.ExchangeRateService
import com.finaxis.platform.accounting.application.revaluation.FxRevaluationService
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.AccountingSchemaFixture
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.FX_REVALUATION_RUN
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.test.web.servlet.request
    .SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.context.TestConstructor
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The revaluation REST surface over HTTP (#445, ADR 0055): the real security chain, the
 * idempotency filter and `SERIALIZABLE` boundary, the service, the engine and PostgreSQL. The token
 * carries the coarse authority each route's `@PreAuthorize` reads; what a caller may do is the
 * database's grants, which the service checks.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList")
class FxRevaluationApiIntegrationTests(
    private val mockMvc: MockMvc,
    private val dsl: DSLContext,
    engine: PostingEngine,
    postings: PostingTransactionBoundary,
    rates: ExchangeRateService,
    revaluations: FxRevaluationService,
    jdbcTemplate: JdbcTemplate,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val fixture =
        FxRevaluationRunFixture(
            dsl,
            engine,
            postings,
            rates,
            revaluations,
            JournalReversalFixture(dsl, engine, tenants, schema, postings),
            tenants,
            schema,
            AccountingSchemaFixture(jdbcTemplate),
        )
    private val json = JsonMapper.builder().build()

    @Test
    fun `a period is previewed, run, replayed by its key, listed and read back`() {
        val s = ready("fx-api-flow")

        val preview =
            get(s, s.admin, "$PATH/preview?fiscal_period_id=${s.tenant.periodId}")
        assertEquals(true, preview.get("applicable").asBoolean())
        assertEquals(1, preview.get("lines_adjusted").asInt())
        assertEquals(
            "200",
            preview
                .get("lines")
                .get(0)
                .text("adjustment_functional")
                .trimZeros(),
        )
        assertEquals(0, journals(s), "a preview writes nothing")

        val key = uuidV7().toString()
        val created =
            run(s, s.admin, s.tenant.periodId, key)
                .andExpect {
                    status { isCreated() }
                    jsonPath("$.run.lines_adjusted") { value(1) }
                    jsonPath("$.run.journals_posted") { value(1) }
                }.body()
        val runId = created.get("run").text("id")
        val journalId = created.get("lines").get(0).text("journal_entry_id")

        val replay =
            run(
                s,
                s.admin,
                s.tenant.periodId,
                key,
            ).andExpect { status { isCreated() } }.body()
        assertEquals(runId, replay.get("run").text("id"), "the same key replays the same answer")
        assertEquals(1, runs(s), "and runs once")
        assertEquals(1, journals(s))

        val list = get(s, s.admin, "$PATH?fiscal_period_id=${s.tenant.periodId}")
        assertEquals(runId, list.get("items").get(0).text("id"))
        assertEquals(1, list.get("page").get("total_items").asInt())
        val detail = get(s, s.admin, "$PATH/$runId")
        assertEquals(journalId, detail.get("lines").get(0).text("journal_entry_id"))
        listOf("account_code", "account_name").forEach { field ->
            assertEquals(
                preview.get("lines").get(0).text(field),
                detail.get("lines").get(0).text(field),
            )
        }
        assertEquals(1, detail.get("total_lines").asInt())
    }

    @Test
    fun `a caller without the code in the database is 403 though the token carries it`() {
        val s = ready("fx-api-403")
        val viewer = fixture.fx.newChecker("viewer-${UUID.randomUUID()}")
        tenants.grantTenantPermissionsExactly(
            s.organisationId,
            viewer,
            AccountingPermissions.FX_REVALUATION_VIEW,
            AccountingPermissions.GL_ACCOUNT_VIEW,
            AccountingPermissions.JOURNAL_VIEW,
        )

        run(s, viewer, s.tenant.periodId).andExpect { status { isForbidden() } }

        assertEquals(0, runs(s))
        assertEquals(0, journals(s))
    }

    @Test
    fun `a missing, unknown or foreign period is refused`() {
        val s = ready("fx-api-bad")
        val other = fixture.scenario("fx-api-bad-other")

        post(s, s.admin, "{}").andExpect { status { isBadRequest() } }
        run(s, s.admin, uuidV7()).andExpect { status { isNotFound() } }
        run(s, s.admin, other.tenant.periodId).andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("accounting.fiscal_period_not_found") }
        }
        mockMvc
            .get("$PATH/${uuidV7()}") { with(authentication(token(s, s.admin))) }
            .andExpect { status { isNotFound() } }
        assertEquals(0, runs(s))
    }

    @Test
    fun `a period not yet ended is a 409 and writes nothing`() {
        val s = fixture.scenario("fx-api-open")
        fixture.post(s, s.usdAsset, PostingSide.DEBIT, "100.00", "130")
        fixture.approveClosing(s, "132")
        fixture.beforePeriodEnd(s)

        run(s, s.admin, s.tenant.periodId).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("accounting.fx_revaluation_period_not_ended") }
        }
        assertEquals(0, runs(s))
    }

    private fun ready(label: String): FxRevaluationRunFixture.Scenario {
        val s = fixture.scenario(label)
        fixture.post(s, s.usdAsset, PostingSide.DEBIT, "100.00", "130")
        fixture.endPeriod(s)
        fixture.approveClosing(s, "132")
        return s
    }

    private fun run(
        s: FxRevaluationRunFixture.Scenario,
        actor: UUID,
        periodId: UUID,
        key: String = uuidV7().toString(),
    ) = post(s, actor, """{"fiscal_period_id":"$periodId"}""", key)

    private fun post(
        s: FxRevaluationRunFixture.Scenario,
        actor: UUID,
        body: String,
        key: String = uuidV7().toString(),
    ): ResultActionsDsl =
        mockMvc.post(PATH) {
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, key)
            contentType = MediaType.APPLICATION_JSON
            content = body
            with(authentication(token(s, actor)))
        }

    private fun get(
        s: FxRevaluationRunFixture.Scenario,
        actor: UUID,
        path: String,
    ): JsonNode =
        mockMvc
            .get(path) { with(authentication(token(s, actor))) }
            .andExpect { status { isOk() } }
            .andReturn()
            .response
            .contentAsString
            .let { json.readTree(it) }

    private fun ResultActionsDsl.body(): JsonNode =
        andReturn().response.contentAsString.let { json.readTree(it) }

    private fun JsonNode.text(field: String): String = get(field).asString()

    private fun String.trimZeros() = toBigDecimal().stripTrailingZeros().toPlainString()

    private fun runs(s: FxRevaluationRunFixture.Scenario) =
        dsl.fetchCount(FX_REVALUATION_RUN, FX_REVALUATION_RUN.ORGANISATION_ID.eq(s.organisationId))

    private fun journals(s: FxRevaluationRunFixture.Scenario) =
        dsl.fetchCount(
            JOURNAL_ENTRY,
            JOURNAL_ENTRY.ORGANISATION_ID
                .eq(s.organisationId)
                .and(JOURNAL_ENTRY.ENTRY_TYPE.eq("REVALUATION")),
        )

    private fun token(
        s: FxRevaluationRunFixture.Scenario,
        actor: UUID,
    ) = AppPrincipalAuthenticationToken(
        AppPrincipal(
            userId = actor,
            keycloakSubject = "user-$actor",
            organisationId = s.organisationId,
            membershipId = uuidV7(),
            branchId = null,
            email = "$actor@fx-api.test",
            fullName = "FX API actor",
            permissions = setOf("fx_revaluation.view", "fx_revaluation.run"),
        ),
    )

    private companion object {
        const val PATH = ApiPaths.ACCOUNTING_FX_REVALUATIONS
    }
}
