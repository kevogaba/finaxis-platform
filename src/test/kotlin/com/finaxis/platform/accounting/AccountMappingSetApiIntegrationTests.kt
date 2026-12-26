package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.AccountingAuditScan
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_MAPPING_SET
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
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
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The account-mapping-set REST surface over HTTP (#518, ADR 0061 D2): the real security chain,
 * the idempotency filter and the SERIALIZABLE boundary, the service and PostgreSQL. The token
 * carries the coarse authority each route's `@PreAuthorize` reads; what a caller may do is the
 * database's grants, which the service checks, so a refusal is the service's own answer.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class AccountMappingSetApiIntegrationTests(
    private val mockMvc: MockMvc,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val json = JsonMapper.builder().build()

    @Test
    fun `a set is proposed, submitted, approved by a second person, retired and read back`() {
        val tenant = tenant("flow")
        val cash = schema.insertAccount(tenant.organisationId, "1010", "ASSET")
        val id =
            post(tenant, tenant.operator, SETS, proposal("FLOW", cash))
                .andExpect {
                    status { isCreated() }
                    jsonPath("$.status") { value("DRAFT") }
                    jsonPath("$.created_by") { value(tenant.operator.toString()) }
                }.body()
                .text("id")

        post(tenant, tenant.operator, "$SETS/$id/submit", null).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("PENDING_APPROVAL") }
            jsonPath("$.submitted_by") { value(tenant.operator.toString()) }
        }
        post(tenant, tenant.approver, "$SETS/$id/approve", null).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("APPROVED") }
            jsonPath("$.decided_by") { value(tenant.approver.toString()) }
        }

        val mappings = get(tenant, tenant.approver, "$SETS/$id/mappings")
        assertEquals(1, mappings.get("items").size())
        assertEquals("CASH", mappings.get("items").get(0).text("account_role"))
        assertEquals(cash.toString(), mappings.get("items").get(0).text("account_id"))
        assertTrue(
            mappings
                .get("items")
                .get(0)
                .text("account_code")
                .isNotBlank(),
        )
        assertTrue(
            mappings
                .get("items")
                .get(0)
                .text("account_name")
                .isNotBlank(),
        )
        assertEquals(1, mappings.get("page").get("total_items").asInt())

        val approved = get(tenant, tenant.approver, "$SETS?status=APPROVED&size=5")
        assertEquals(id, approved.get("items").get(0).text("id"))

        post(tenant, tenant.admin, "$SETS/$id/retire", reason("Superseded")).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("RETIRED") }
            jsonPath("$.status_reason") { value("Superseded") }
        }
        AccountingAuditScan.assertCarriesNoFreeText(dsl, tenant.organisationId, "Superseded")
    }

    @Test
    fun `the author amends, a stale row version is refused and the duties hold`() {
        val tenant = tenant("duties")
        val cash = schema.insertAccount(tenant.organisationId, "1010", "ASSET")
        val id = post(tenant, tenant.operator, SETS, proposal("DUTIES", cash)).body().text("id")

        patch(tenant, tenant.admin, "$SETS/$id", """{"row_version":0,"name":"Taken"}""")
            .andExpect {
                status { isForbidden() }
                jsonPath("$.code") { value("accounting.mapping_set_not_the_maker") }
            }
        patch(tenant, tenant.operator, "$SETS/$id", """{"row_version":7,"name":"Stale"}""")
            .andExpect {
                status { isConflict() }
                jsonPath("$.code") { value("accounting.mapping_set_stale") }
            }
        patch(tenant, tenant.operator, "$SETS/$id", """{"row_version":0,"name":"Renamed"}""")
            .andExpect {
                status { isOk() }
                jsonPath("$.name") { value("Renamed") }
                jsonPath("$.row_version") { value(1) }
            }
        patch(tenant, tenant.operator, "$SETS/$id", """{"row_version":1}""").andExpect {
            status { isBadRequest() }
        }

        post(tenant, tenant.operator, "$SETS/$id/approve", null).andExpect {
            status { isForbidden() }
            jsonPath("$.detail") { value("Missing permission: account_mapping.approve.") }
        }
        post(tenant, tenant.approver, SETS, proposal("NOPE", cash)).andExpect {
            status { isForbidden() }
            jsonPath("$.detail") { value("Missing permission: account_mapping.propose.") }
        }
        val unknownRole =
            """{"code":"BADROLE","name":"Bad","mappings":""" +
                """[{"account_role":"NOT_A_ROLE","account_id":"$cash"}]}"""
        post(tenant, tenant.operator, SETS, unknownRole).andExpect {
            status { isBadRequest() }
        }
        post(tenant, tenant.operator, "$SETS/$id/cancel", null).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("accounting.mapping_set_reason_required") }
        }
    }

    @Test
    fun `return and cancel answer over HTTP, and a viewer is refused every decision`() {
        val tenant = tenant("decisions")
        val cash = schema.insertAccount(tenant.organisationId, "1010", "ASSET")
        val returned =
            post(tenant, tenant.operator, SETS, proposal("RETURNED", cash)).body().text("id")
        post(tenant, tenant.operator, "$SETS/$returned/submit", null).andExpect {
            status { isOk() }
        }
        listOf(
            "approve" to """{"row_version":0}""",
            "return" to """{"row_version":0,"reason":"Read earlier"}""",
        ).forEach { (act, stale) ->
            post(tenant, tenant.approver, "$SETS/$returned/$act", stale).andExpect {
                status { isConflict() }
                jsonPath("$.code") { value("accounting.mapping_set_stale") }
            }
        }
        post(tenant, tenant.approver, "$SETS/$returned/return", reason("Needs a second look"))
            .andExpect {
                status { isOk() }
                jsonPath("$.status") { value("DRAFT") }
            }

        val cancelled =
            post(tenant, tenant.operator, SETS, proposal("CANCELLED", cash)).body().text("id")
        post(tenant, tenant.operator, "$SETS/$cancelled/cancel", reason("Abandoned")).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("CANCELLED") }
        }

        // The viewer holds the view and nothing that decides: each act is refused at its gate,
        // whatever state the set is in.
        post(tenant, tenant.operator, "$SETS/$returned/submit", null, VIEWER).andExpect {
            status { isForbidden() }
        }
        post(tenant, tenant.operator, "$SETS/$returned/approve", null, VIEWER).andExpect {
            status { isForbidden() }
        }
        post(tenant, tenant.approver, "$SETS/$returned/return", reason("No"), VIEWER).andExpect {
            status { isForbidden() }
        }
        post(tenant, tenant.operator, "$SETS/$returned/retire", reason("No"), VIEWER).andExpect {
            status { isForbidden() }
        }
        post(tenant, tenant.operator, "$SETS/$returned/cancel", reason("No"), VIEWER).andExpect {
            status { isForbidden() }
        }
    }

    @Test
    fun `a stranger reads nothing and a repeated create with one key applies once`() {
        val tenant = tenant("replay")
        val stranger = tenant("replay-other")
        val cash = schema.insertAccount(tenant.organisationId, "1010", "ASSET")
        val key = uuidV7().toString()
        val body = proposal("REPLAY", cash)

        val first =
            postWithKey(tenant, tenant.operator, SETS, body, key)
                .andExpect { status { isCreated() } }
                .body()
        val replayed =
            postWithKey(tenant, tenant.operator, SETS, body, key)
                .andExpect { status { isCreated() } }
                .body()
        assertEquals(first.text("id"), replayed.text("id"))
        assertEquals(
            1,
            dsl.fetchCount(
                GL_ACCOUNT_MAPPING_SET,
                GL_ACCOUNT_MAPPING_SET.ORGANISATION_ID.eq(tenant.organisationId),
            ),
        )

        mockMvc
            .get("$SETS/${first.text("id")}") {
                with(authentication(token(stranger, stranger.admin)))
            }.andExpect {
                status { isNotFound() }
                jsonPath("$.code") { value("accounting.mapping_set_not_found") }
            }
    }

    private fun proposal(
        code: String,
        cash: UUID,
    ) = """
        {
          "code": "$code",
          "name": "Probe set",
          "mappings": [{"account_role": "CASH", "account_id": "$cash"}]
        }
        """.trimIndent()

    private fun reason(text: String) = """{"reason":"$text"}"""

    private fun post(
        tenant: ExchangeRateTenantFixture,
        actor: UUID,
        path: String,
        body: String?,
        authorities: Set<String> = AUTHORITIES,
    ): ResultActionsDsl = send(token(tenant, actor, authorities), path, body, uuidV7().toString())

    private fun postWithKey(
        tenant: ExchangeRateTenantFixture,
        actor: UUID,
        path: String,
        body: String?,
        key: String,
    ): ResultActionsDsl = send(token(tenant, actor), path, body, key)

    private fun send(
        token: AppPrincipalAuthenticationToken,
        path: String,
        body: String?,
        key: String,
    ): ResultActionsDsl =
        mockMvc.post(path) {
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, key)
            if (body != null) {
                contentType = MediaType.APPLICATION_JSON
                content = body
            }
            with(authentication(token))
        }

    private fun patch(
        tenant: ExchangeRateTenantFixture,
        actor: UUID,
        path: String,
        body: String,
    ): ResultActionsDsl =
        mockMvc.patch(path) {
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
            contentType = MediaType.APPLICATION_JSON
            content = body
            with(authentication(token(tenant, actor)))
        }

    private fun get(
        tenant: ExchangeRateTenantFixture,
        actor: UUID,
        path: String,
    ): JsonNode =
        mockMvc
            .get(path) { with(authentication(token(tenant, actor))) }
            .andExpect { status { isOk() } }
            .andReturn()
            .response
            .contentAsString
            .let { json.readTree(it) }

    private fun ResultActionsDsl.body(): JsonNode =
        andReturn().response.contentAsString.let { json.readTree(it) }

    private fun JsonNode.text(field: String): String = get(field).asString()

    private fun token(
        tenant: ExchangeRateTenantFixture,
        actor: UUID,
        authorities: Set<String> = AUTHORITIES,
    ) = AppPrincipalAuthenticationToken(
        AppPrincipal(
            userId = actor,
            keycloakSubject = "user-$actor",
            organisationId = tenant.organisationId,
            membershipId = uuidV7(),
            branchId = null,
            email = "$actor@mapping-api.test",
            fullName = "Mapping API actor",
            permissions = authorities,
        ),
    )

    private fun tenant(label: String) =
        ExchangeRateTenantFixture(tenants, dsl, "mapping-$label", seedUser())

    /** A user of its own, so no tenant here joins the local administrator's organisations. */
    private fun seedUser(): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.ID, id)
            .set(USER_ACCOUNT.USERNAME, "mappingapi-$id")
            .set(USER_ACCOUNT.EMAIL, "mappingapi-$id@seed.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, "mappingapi")
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
            .execute()
        return id
    }

    private companion object {
        const val SETS = ApiPaths.ACCOUNTING_ACCOUNT_MAPPING_SETS

        val VIEWER = setOf("gl_account.view", "account_mapping.view")

        val AUTHORITIES =
            setOf(
                "gl_account.view",
                "account_mapping.view",
                "account_mapping.propose",
                "account_mapping.approve",
            )
    }
}
