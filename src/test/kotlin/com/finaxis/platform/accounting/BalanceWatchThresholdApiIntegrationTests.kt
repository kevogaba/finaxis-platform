package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.support.AccountingAuditScan
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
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
import org.springframework.test.web.servlet.post
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The balance-watch threshold REST surface over HTTP (#449): the real security chain, the
 * idempotency filter and SERIALIZABLE boundary, the service and PostgreSQL. The token carries the
 * coarse authority each route's `@PreAuthorize` reads; what a caller may do is the database's
 * grants, which the service checks, so a test of a service refusal gives the token every
 * authority and the database role less.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class BalanceWatchThresholdApiIntegrationTests(
    private val mockMvc: MockMvc,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val json = JsonMapper.builder().build()

    @Test
    fun `a threshold is proposed, approved by a second person, superseded and read back`() {
        val tenant = tenant("flow")
        val first =
            post(tenant, tenant.admin, THRESHOLDS, proposal("SUSPENSE", "1250.5"))
                .andExpect {
                    status { isCreated() }
                    jsonPath("$.status") { value("PENDING") }
                    jsonPath("$.watch_kind") { value("SUSPENSE") }
                    jsonPath("$.threshold_amount") { value("1250.500000") }
                    jsonPath("$.proposed_by") { value(tenant.admin.toString()) }
                }.body()
                .text("id")

        post(tenant, tenant.secondAdmin, "$THRESHOLDS/$first/approve", null).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("APPROVED") }
            jsonPath("$.decided_by") { value(tenant.secondAdmin.toString()) }
        }
        val successor =
            post(tenant, tenant.admin, THRESHOLDS, proposal("SUSPENSE", "10"))
                .andExpect { status { isCreated() } }
                .body()
                .text("id")
        post(tenant, tenant.secondAdmin, "$THRESHOLDS/$successor/approve", null)
            .andExpect { status { isOk() } }

        assertEquals(
            "SUPERSEDED",
            get(tenant, tenant.operator, "$THRESHOLDS/$first").text("status"),
        )
        val approved = get(tenant, tenant.approver, "$THRESHOLDS?status=APPROVED&size=5")
        assertEquals(successor, approved.get("items").get(0).text("id"))
        val all = get(tenant, tenant.approver, THRESHOLDS)
        assertEquals(2, all.get("page").get("total_items").asInt())
        AccountingAuditScan.assertCarriesNoFreeText(dsl, tenant.organisationId)
    }

    @Test
    fun `the proposer never decides and the seeded accounting roles never propose`() {
        val tenant = tenant("duties")
        val id =
            post(tenant, tenant.admin, THRESHOLDS, proposal("CLEARING", "5"))
                .body()
                .text("id")

        post(tenant, tenant.admin, "$THRESHOLDS/$id/approve", null).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("accounting.balance_watch_threshold_self_approval") }
        }
        post(tenant, tenant.secondAdmin, "$THRESHOLDS/$id/withdraw", null).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("accounting.balance_watch_threshold_not_the_proposer") }
        }
        post(tenant, tenant.operator, THRESHOLDS, proposal("CLEARING", "6")).andExpect {
            status { isForbidden() }
            jsonPath("$.detail") {
                value("Missing permission: balance_watch_threshold.propose.")
            }
        }
        post(tenant, tenant.approver, "$THRESHOLDS/$id/approve", null).andExpect {
            status { isForbidden() }
            jsonPath("$.detail") {
                value("Missing permission: balance_watch_threshold.approve.")
            }
        }
    }

    @Test
    fun `a rejection needs a reason, an invalid body is refused and a stranger reads nothing`() {
        val tenant = tenant("refusals")
        val stranger = tenant("refusals-other")
        val id = post(tenant, tenant.admin, THRESHOLDS, proposal("SUSPENSE", "1")).body().text("id")

        post(tenant, tenant.secondAdmin, "$THRESHOLDS/$id/reject", null).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("accounting.balance_watch_threshold_reason_required") }
        }
        post(tenant, tenant.secondAdmin, "$THRESHOLDS/$id/reject", """{"reason":"Too high"}""")
            .andExpect {
                status { isOk() }
                jsonPath("$.status") { value("REJECTED") }
                jsonPath("$.decision_reason") { value("Too high") }
            }
        post(tenant, tenant.admin, THRESHOLDS, proposal("SUSPENSE", "-1")).andExpect {
            status { isBadRequest() }
        }
        post(tenant, tenant.admin, THRESHOLDS, """{"watch_kind":"OTHER","threshold_amount":"1"}""")
            .andExpect { status { isBadRequest() } }
        mockMvc
            .get("$THRESHOLDS/$id") {
                with(authentication(token(stranger, stranger.admin)))
            }.andExpect {
                status { isNotFound() }
                jsonPath("$.code") { value("accounting.balance_watch_threshold_not_found") }
            }
    }

    private fun proposal(
        kind: String,
        amount: String,
    ) = """{"watch_kind":"$kind","threshold_amount":"$amount"}"""

    private fun post(
        tenant: ExchangeRateTenantFixture,
        actor: UUID,
        path: String,
        body: String?,
    ): ResultActionsDsl =
        mockMvc.post(path) {
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
            if (body != null) {
                contentType = MediaType.APPLICATION_JSON
                content = body
            }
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
    ) = AppPrincipalAuthenticationToken(
        AppPrincipal(
            userId = actor,
            keycloakSubject = "user-$actor",
            organisationId = tenant.organisationId,
            membershipId = uuidV7(),
            branchId = null,
            email = "$actor@watch-api.test",
            fullName = "Watch API actor",
            permissions = AUTHORITIES,
        ),
    )

    private fun tenant(label: String) =
        ExchangeRateTenantFixture(tenants, dsl, "watch-$label", seedUser())

    /** A user of its own, so no tenant here joins the local administrator's organisations. */
    private fun seedUser(): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.ID, id)
            .set(USER_ACCOUNT.USERNAME, "watchapi-$id")
            .set(USER_ACCOUNT.EMAIL, "watchapi-$id@seed.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, "watchapi")
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
            .execute()
        return id
    }

    private companion object {
        const val THRESHOLDS = ApiPaths.ACCOUNTING_BALANCE_WATCH_THRESHOLDS

        val AUTHORITIES =
            setOf(
                "gl_account.view",
                "balance_watch_threshold.propose",
                "balance_watch_threshold.approve",
            )
    }
}
