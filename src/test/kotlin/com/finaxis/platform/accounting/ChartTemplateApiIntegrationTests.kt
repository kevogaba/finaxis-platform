package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.support.AccountingAuditScan
import com.finaxis.platform.accounting.support.ChartTemplateFixture
import com.finaxis.platform.accounting.support.ChartTemplateFixture.AccountRow
import com.finaxis.platform.accounting.support.ReportingLineFixture
import com.finaxis.platform.accounting.support.ReportingLineFixture.LineRow
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.application.packs.PackVersionDecisionService
import com.finaxis.platform.regulatory.application.packs.PackVersionProposalService
import com.finaxis.platform.regulatory.application.query.RegulatoryQueryTestSupport
import com.finaxis.platform.regulatory.bindings.RegulatoryBindingTestSupport
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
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
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The chart-template REST surface over HTTP (#523): the real security chain, the idempotency
 * filter and SERIALIZABLE boundary, the services and PostgreSQL. The pack is fresh, of market `XW`
 * and the years 2083 to 2084, which are reserved to this class.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ChartTemplateApiIntegrationTests(
    private val mockMvc: MockMvc,
    private val dsl: DSLContext,
    organisations: OrganisationProvisioningService,
    proposals: PackVersionProposalService,
    decisions: PackVersionDecisionService,
    database: IsolatedPostgresDatabase,
) {
    private val tenants = TenantAdminOrganisationFixture(organisations, dsl)
    private val bindings = RegulatoryBindingTestSupport(dsl, database.ownerDsl)
    private val packs = RegulatoryQueryTestSupport(database.ownerDsl, proposals, decisions)
    private val lines = ReportingLineFixture(database.ownerDsl)
    private val templates = ChartTemplateFixture(database.ownerDsl)
    private val json = JsonMapper.builder().build()

    @Test
    fun `a template is listed, previewed, requested, approved once and read back`() {
        val tenant = tenant()
        val templateId = templates.template(tenant.packId, chart())
        tenants.grantTenantPermissionsWithViews(
            tenant.organisationId,
            tenant.maker,
            "chart_template.approve",
        )

        val offered = get(tenant, tenant.maker, TEMPLATES)
        assertEquals(1, offered.get("page").get("total_items").asInt())
        val preview =
            get(tenant, tenant.maker, "$TEMPLATES/$templateId/accounts?language_code=sw&size=1")
        assertEquals(2, preview.get("page").get("total_items").asInt())
        assertEquals("Akaunti 1000", preview.text("items", 0, "names", "sw"))

        val adoption =
            post(tenant, tenant.maker, ADOPTIONS, request(templateId))
                .andExpect {
                    status { isCreated() }
                    jsonPath("$.status") { value("PENDING_APPROVAL") }
                }.body()
                .text("id")
        send("$ADOPTIONS/$adoption/approve", null, token(tenant, tenant.maker))
            .andExpect {
                status { isForbidden() }
                jsonPath("$.code") { value("accounting.chart_template_adoption_self_approval") }
            }
        val key = uuidV7().toString()
        val first =
            post(tenant, tenant.checker, "$ADOPTIONS/$adoption/approve", null, key)
                .andExpect {
                    status { isOk() }
                    jsonPath("$.status") { value("APPROVED") }
                    jsonPath("$.account_count") { value(2) }
                }.body()
        val again =
            post(tenant, tenant.checker, "$ADOPTIONS/$adoption/approve", null, key)
                .andExpect { status { isOk() } }
                .body()
        assertEquals(first, again)

        val listed = get(tenant, tenant.maker, "$ADOPTIONS?status=APPROVED")
        assertEquals(adoption, listed.text("items", 0, "id"))
        assertEquals("APPROVED", get(tenant, tenant.maker, "$ADOPTIONS/$adoption").text("status"))
        AccountingAuditScan.assertCarriesNoFreeText(dsl, tenant.organisationId)
        // The maker's acts run in the checker's request and must not carry the checker's subject.
        assertEquals(
            setOf(tenant.maker to null),
            actors(tenant, "gl_account.create") + actors(tenant, "gl_account.submit"),
        )
        assertEquals(
            setOf(tenant.checker to "user-${tenant.checker}"),
            actors(tenant, "gl_account.approve"),
        )
    }

    @Test
    fun `each mutation route needs its own authority`() {
        val tenant = tenant()
        val templateId = templates.template(tenant.packId, chart())
        val adoption =
            post(tenant, tenant.maker, ADOPTIONS, request(templateId)).body().text("id")
        val adoptOnly = setOf("gl_account.view", "chart_template.adopt")
        val approveOnly = setOf("gl_account.view", "chart_template.approve")

        listOf(
            Triple(ADOPTIONS, request(templateId), approveOnly),
            Triple("$ADOPTIONS/$adoption/withdraw", null, approveOnly),
            Triple("$ADOPTIONS/$adoption/approve", null, adoptOnly),
            Triple("$ADOPTIONS/$adoption/reject", """{"reason":"No"}""", adoptOnly),
        ).forEach { (route, body, held) ->
            // The stored grants would allow the act: only the route's authority is missing.
            val actor = if (held == approveOnly) tenant.maker else tenant.checker
            send(route, body, token(tenant, actor, held))
                .andExpect { status { isForbidden() } }
        }
    }

    private fun actors(
        tenant: Tenant,
        action: String,
    ): Set<Pair<UUID, String?>> =
        dsl
            .selectFrom(AUDIT_EVENT)
            .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.organisationId))
            .and(AUDIT_EVENT.ACTION.eq(action))
            .fetch()
            .map { it.actorUserId!! to it.actorExternalSubject }
            .toSet()

    @Test
    fun `a preview refuses a language a later page lacks`() {
        val tenant = tenant()
        val rows =
            listOf(
                AccountRow("1010"),
                AccountRow("1020", names = """{"en":"Bank"}""", sortOrder = 1),
            )
        val templateId = templates.template(tenant.packId, rows)

        mockMvc
            .get("$TEMPLATES/$templateId/accounts?language_code=sw&size=1") {
                with(authentication(token(tenant, tenant.maker)))
            }.andExpect {
                status { isUnprocessableContent() }
                jsonPath("$.code") {
                    value("accounting.chart_template_language_unavailable")
                }
            }
    }

    @Test
    fun `a rejection and a withdrawal are served`() {
        val tenant = tenant()
        val templateId = templates.template(tenant.packId, chart())
        val first = post(tenant, tenant.maker, ADOPTIONS, request(templateId)).body().text("id")
        post(tenant, tenant.checker, "$ADOPTIONS/$first/reject", """{"reason":"Wrong one"}""")
            .andExpect {
                status { isOk() }
                jsonPath("$.status_reason") { value("Wrong one") }
            }
        val second = post(tenant, tenant.maker, ADOPTIONS, request(templateId)).body().text("id")
        post(tenant, tenant.maker, "$ADOPTIONS/$second/withdraw", null).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("WITHDRAWN") }
        }
        post(tenant, tenant.maker, ADOPTIONS, """{"language_code":"en"}""")
            .andExpect { status { isBadRequest() } }
    }

    @Test
    fun `a tenant sees only its pack's templates and needs the authority of each route`() {
        val tenant = tenant()
        val other = tenant()
        val foreign = templates.template(other.packId, chart())
        val own = templates.template(tenant.packId, chart())

        mockMvc
            .get("$TEMPLATES/$foreign/accounts?language_code=en") {
                with(authentication(token(tenant, tenant.maker)))
            }.andExpect { status { isNotFound() } }
        val theirs = post(other, other.maker, ADOPTIONS, request(foreign)).body().text("id")
        mockMvc
            .get("$ADOPTIONS/$theirs") {
                with(authentication(token(tenant, tenant.maker)))
            }.andExpect { status { isNotFound() } }
        post(tenant, tenant.checker, "$ADOPTIONS/$theirs/approve", null)
            .andExpect { status { isNotFound() } }

        val nothing = emptySet<String>()
        listOf(TEMPLATES, "$TEMPLATES/$own/accounts?language_code=en", ADOPTIONS)
            .forEach { route ->
                mockMvc
                    .get(route) {
                        with(authentication(token(tenant, tenant.maker, nothing)))
                    }.andExpect { status { isForbidden() } }
            }
        mockMvc
            .post(ADOPTIONS) {
                contentType = MediaType.APPLICATION_JSON
                content = request(own)
                with(authentication(token(tenant, tenant.maker, nothing)))
            }.andExpect { status { isForbidden() } }
    }

    @Test
    fun `the platform reads every pack and a tenant context is refused`() {
        val tenant = tenant()
        val templateId = templates.template(tenant.packId, chart(), "RETIRED")
        val operator = tenants.createPlatformOperator("template-api-platform")

        val page = platform(operator, "$PLATFORM_TEMPLATES?pack_id=${tenant.packId}")
        assertEquals(1, page.get("page").get("total_items").asInt())
        assertEquals(
            "RETIRED",
            platform(operator, "$PLATFORM_TEMPLATES/$templateId").text("status"),
        )
        val accounts = platform(operator, "$PLATFORM_TEMPLATES/$templateId/accounts")
        assertEquals("Akaunti 1000", accounts.text("items", 0, "names", "sw"))
        val found =
            platform(operator, "$PLATFORM_LINES?pack_id=${tenant.packId}&as_of=01-06-2083")
        assertEquals("LINE_1", found.text("items", 0, "line_code"))

        listOf(
            PLATFORM_TEMPLATES,
            "$PLATFORM_TEMPLATES/$templateId",
            "$PLATFORM_TEMPLATES/$templateId/accounts",
            "$PLATFORM_LINES?pack_id=${tenant.packId}",
        ).forEach { route ->
            mockMvc
                .get(route) {
                    with(authentication(token(tenant, tenant.maker, AUTHORITIES)))
                }.andExpect {
                    status { isForbidden() }
                    jsonPath("$.code") { value("platform_context_required") }
                }
        }
        val stranger = packs.bareUser("template-api-stranger")
        mockMvc
            .get(PLATFORM_TEMPLATES) {
                with(authentication(principal(stranger, PlatformOrganisation.ID, AUTHORITIES)))
            }.andExpect { status { isForbidden() } }
    }

    private fun chart(): List<AccountRow> =
        listOf(
            AccountRow("1000", usage = "HEADER"),
            AccountRow(
                "1010",
                parent = "1000",
                classifications = """{"CASH_FLOW":{"CASH_FLOW":"LINE_1"}}""",
            ),
        )

    private fun request(templateId: UUID) =
        """{"chart_template_id":"$templateId","language_code":"en"}"""

    private fun tenant(): Tenant {
        val pack = packs.freshPack(MARKET)
        val parameters =
            packs.parametersOf(pack).filterNot { it.parameterKey == SCHEMES_KEY } +
                ProposedParameter(SCHEMES_KEY, null, """["CASH_FLOW"]""", "ADR 0061 A5")
        packs.approved(
            tenants.createPlatformOperator("template-api-maker"),
            tenants.createPlatformOperator("template-api-checker"),
            pack,
            FROM,
            parameters,
        )
        val organisationId = bindings.insertOrganisation(market = MARKET, status = "ACTIVE")
        bindings.insertBusinessDate(organisationId, BUSINESS_DATE)
        bindings.insertBinding(organisationId, pack.id, "ACTIVE", effectiveFrom = FROM)
        val maker = packs.bareUser("template-api-actor")
        val checker = packs.bareUser("template-api-second")
        tenants.grantTenantPermissionsWithViews(organisationId, maker, "chart_template.adopt")
        tenants.grantTenantPermissionsWithViews(
            organisationId,
            checker,
            "chart_template.approve",
        )
        lines.line(LineRow(pack.id))
        return Tenant(organisationId, maker, checker, pack.id)
    }

    private fun post(
        tenant: Tenant,
        actor: UUID,
        path: String,
        body: String?,
        key: String = uuidV7().toString(),
    ): ResultActionsDsl {
        val held = if (actor == tenant.maker) MAKER_AUTHORITIES else CHECKER_AUTHORITIES
        return send(path, body, token(tenant, actor, held), key)
    }

    private fun send(
        path: String,
        body: String?,
        caller: AppPrincipalAuthenticationToken,
        key: String = uuidV7().toString(),
    ): ResultActionsDsl =
        mockMvc.post(path) {
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, key)
            if (body != null) {
                contentType = MediaType.APPLICATION_JSON
                content = body
            }
            with(authentication(caller))
        }

    private fun get(
        tenant: Tenant,
        actor: UUID,
        path: String,
    ): JsonNode =
        mockMvc
            .get(path) { with(authentication(token(tenant, actor))) }
            .andExpect { status { isOk() } }
            .body()

    private fun platform(
        actor: UUID,
        path: String,
    ): JsonNode =
        mockMvc
            .get(path) {
                with(authentication(principal(actor, PlatformOrganisation.ID, AUTHORITIES)))
            }.andExpect { status { isOk() } }
            .body()

    private fun ResultActionsDsl.body(): JsonNode =
        andReturn().response.contentAsString.let { json.readTree(it) }

    private fun JsonNode.text(vararg path: Any): String =
        path
            .fold(this) { node, step ->
                if (step is Int) node.get(step) else node.get(step as String)
            }.asString()

    private fun token(
        tenant: Tenant,
        actor: UUID,
        authorities: Set<String> = AUTHORITIES,
    ) = principal(actor, tenant.organisationId, authorities)

    private fun principal(
        actor: UUID,
        organisationId: UUID,
        authorities: Set<String>,
    ) = AppPrincipalAuthenticationToken(
        AppPrincipal(
            userId = actor,
            keycloakSubject = "user-$actor",
            organisationId = organisationId,
            membershipId = uuidV7(),
            branchId = null,
            email = "$actor@chart-template.test",
            fullName = "Chart template actor",
            permissions = authorities,
        ),
    )

    private class Tenant(
        val organisationId: UUID,
        val maker: UUID,
        val checker: UUID,
        val packId: UUID,
    )

    private companion object {
        const val TEMPLATES = ApiPaths.ACCOUNTING_CHART_TEMPLATES
        const val ADOPTIONS = ApiPaths.ACCOUNTING_CHART_TEMPLATE_ADOPTIONS
        const val PLATFORM_TEMPLATES = ApiPaths.PLATFORM_CHART_TEMPLATES
        const val PLATFORM_LINES = ApiPaths.PLATFORM_REPORTING_LINES
        const val MARKET = "XW"
        const val SCHEMES_KEY = "required_classification_schemes"
        val MAKER_AUTHORITIES = setOf("gl_account.view", "chart_template.adopt")
        val CHECKER_AUTHORITIES = setOf("gl_account.view", "chart_template.approve")
        val AUTHORITIES =
            setOf(
                "gl_account.view",
                "chart_template.adopt",
                "chart_template.approve",
                "regulatory_pack.view",
            )
        val FROM: LocalDate = LocalDate.of(2083, 1, 1)
        val BUSINESS_DATE: LocalDate = LocalDate.of(2083, 6, 1)
    }
}
