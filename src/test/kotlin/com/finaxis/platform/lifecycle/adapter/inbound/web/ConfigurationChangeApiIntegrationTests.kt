package com.finaxis.platform.lifecycle.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.audit.ColumnChange
import com.finaxis.platform.common.audit.ConfigurationChange
import com.finaxis.platform.common.audit.ConfigurationChangeRecorder
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Full-stack proof of `GET /api/v1/tenant/configuration-changes` (#504, ADR 0060 D9): the page is
 * newest first and bounded, each filter narrows to the rows it names, another tenant's rows never
 * appear, a sensitive value is served masked, and a caller without `config_change.view` in the
 * database is refused by the service with a named 403.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class ConfigurationChangeApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val dsl: DSLContext,
        private val apiJsonCodec: ApiJsonCodec,
        private val recorder: ConfigurationChangeRecorder,
        transactionManager: PlatformTransactionManager,
        organisationProvisioningService: OrganisationProvisioningService,
    ) {
        private val fixture = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
        private val tx = TransactionTemplate(transactionManager)

        @Test
        fun `the tenant administrator reads the tenant's changes newest first, paginated`() {
            val admin = seedUser()
            val tenant = fixture.createActiveOrganisation("cc-page", admin)
            val entity = uuidV7()
            seed(tenant, admin, entity, ColumnChange.added("a", 1))
            seed(tenant, admin, entity, ColumnChange.modified("a", 1, 2))
            seed(tenant, admin, entity, ColumnChange.deleted("a", 2))

            val first = get(tenant, admin, "entity_type=TEST_ENTITY&entity_id=$entity&size=2")
            assertEquals(3, first.path("page").path("total_items").asLong())
            assertEquals(
                listOf("DELETE", "MODIFY"),
                first.path("items").elements().map { it.path("change_kind").asString() },
            )
            assertEquals("2", first.path("items")[0].path("old_value_json").asString())
            assertTrue(first.path("items")[0].path("new_value_json").isNull)

            val second =
                get(tenant, admin, "entity_type=TEST_ENTITY&entity_id=$entity&size=2&page=1")
            assertEquals(
                listOf("ADD"),
                second.path("items").elements().map {
                    it.path("change_kind").asString()
                },
            )
        }

        @Test
        fun `filters narrow by entity, actor and window`() {
            val admin = seedUser()
            val other = seedUser()
            val tenant = fixture.createActiveOrganisation("cc-filter", admin)
            val entityX = uuidV7()
            val entityY = uuidV7()
            seed(tenant, admin, entityX, ColumnChange.added("a", 1))
            seed(tenant, other, entityY, ColumnChange.added("a", 2))

            val byActor = get(tenant, admin, "actor_id=$other")
            assertEquals(
                listOf(entityY.toString()),
                byActor
                    .path("items")
                    .elements()
                    .map { it.path("entity_id").asString() }
                    .distinct(),
            )
            val byEntity = get(tenant, admin, "entity_id=$entityX")
            assertEquals(1, byEntity.path("page").path("total_items").asLong())
            val windowAfter = get(tenant, admin, "occurred_from=2999-01-01T00:00:00Z")
            assertEquals(0, windowAfter.path("page").path("total_items").asLong())
            val windowBefore = get(tenant, admin, "occurred_to=2000-01-01T00:00:00Z")
            assertEquals(0, windowBefore.path("page").path("total_items").asLong())
        }

        @Test
        fun `a bad window or entity type is a 400 naming the parameter`() {
            val admin = seedUser()
            val tenant = fixture.createActiveOrganisation("cc-bad", admin)
            assertBadRequest(
                tenant,
                admin,
                "occurred_from=2026-02-01T00:00:00Z&occurred_to=2026-01-01T00:00:00Z",
                "occurred_to",
            )
            assertBadRequest(tenant, admin, "entity_type=bad!", "entity_type")
            assertBadRequest(tenant, admin, "page=-1", null)
            assertBadRequest(tenant, admin, "size=0", null)
        }

        @Test
        fun `another tenant's changes are never returned`() {
            val adminA = seedUser()
            val adminB = seedUser()
            val tenantA = fixture.createActiveOrganisation("cc-iso-a", adminA)
            val tenantB = fixture.createActiveOrganisation("cc-iso-b", adminB)
            val entity = uuidV7()
            seed(tenantB, adminB, entity, ColumnChange.added("a", 1))

            val body = get(tenantA, adminA, "entity_id=$entity")
            assertEquals(0, body.path("page").path("total_items").asLong())
        }

        @Test
        fun `a member without config change view is refused by the service`() {
            val member = seedUser()
            val tenant =
                fixture.createActiveOrganisationWithMember(
                    "cc-noview",
                    member,
                    "audit.view",
                )
            mockMvc
                .get(ApiPaths.CONFIGURATION_CHANGES) {
                    with(authentication(token(member, tenant)))
                }.andExpect {
                    status { isForbidden() }
                    jsonPath("$.detail") { value("Missing permission: config_change.view.") }
                }
        }

        @Test
        fun `a platform context is refused by the tenant route, even holding the permission`() {
            val operator = seedUser()

            mockMvc
                .get(ApiPaths.CONFIGURATION_CHANGES) {
                    with(authentication(token(operator, PlatformOrganisation.ID)))
                }.andExpect {
                    status { isForbidden() }
                    jsonPath("$.code") { value("tenant_context_required") }
                }
        }

        @Test
        fun `a masked change is served masked`() {
            val admin = seedUser()
            val tenant = fixture.createActiveOrganisation("cc-mask", admin)
            val entity = uuidV7()
            seed(tenant, admin, entity, ColumnChange.modified("k", "secret-a", "secret-b", true))

            val item = get(tenant, admin, "entity_id=$entity").path("items")[0]
            assertTrue(item.path("value_masked").asBoolean())
            assertEquals("\"***REDACTED***\"", item.path("old_value_json").asString())
            assertEquals("\"***REDACTED***\"", item.path("new_value_json").asString())
            assertFalse(item.toString().contains("secret"))
        }

        private fun seed(
            organisationId: UUID,
            actorId: UUID,
            entityId: UUID,
            column: ColumnChange,
        ) {
            tx.executeWithoutResult {
                recorder.record(
                    ConfigurationChange(
                        organisationId = organisationId,
                        actorId = actorId,
                        module = "lifecycle",
                        entityType = "TEST_ENTITY",
                        entityId = entityId,
                        tableAffected = "test_entity",
                        columns = listOf(column),
                    ),
                )
            }
        }

        private fun get(
            organisationId: UUID,
            actorId: UUID,
            query: String,
        ): JsonNode {
            val body =
                mockMvc
                    .get("${ApiPaths.CONFIGURATION_CHANGES}?$query") {
                        with(authentication(token(actorId, organisationId)))
                    }.andExpect { status { isOk() } }
                    .andReturn()
                    .response.contentAsString
            return apiJsonCodec.mapper.readTree(body)
        }

        private fun assertBadRequest(
            tenant: UUID,
            actor: UUID,
            query: String,
            field: String?,
        ) {
            mockMvc
                .get("${ApiPaths.CONFIGURATION_CHANGES}?$query") {
                    with(authentication(token(actor, tenant)))
                }.andExpect {
                    status { isBadRequest() }
                    if (field != null) {
                        jsonPath("$.violations[0].field") { value(field) }
                    }
                }
        }

        private fun JsonNode.elements(): List<JsonNode> = List(size()) { this[it] }

        private fun seedUser(): UUID {
            val id = uuidV7()
            val now = OffsetDateTime.now()
            dsl
                .insertInto(USER_ACCOUNT)
                .set(USER_ACCOUNT.ID, id)
                .set(USER_ACCOUNT.USERNAME, "cc-$id")
                .set(USER_ACCOUNT.EMAIL, "cc-$id@example.test")
                .set(USER_ACCOUNT.DISPLAY_NAME, "Configuration Change User")
                .set(USER_ACCOUNT.STATUS, "ACTIVE")
                .set(USER_ACCOUNT.CREATED_AT, now)
                .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
                .set(USER_ACCOUNT.UPDATED_AT, now)
                .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
                .execute()
            return id
        }

        private fun token(
            userId: UUID,
            organisationId: UUID,
        ) = AppPrincipalAuthenticationToken(
            AppPrincipal(
                userId = userId,
                keycloakSubject = "cc-user-$userId",
                organisationId = organisationId,
                membershipId = uuidV7(),
                email = "cc@example.test",
                fullName = "Configuration Change User",
                permissions = setOf("config_change.view"),
            ),
        )
    }
