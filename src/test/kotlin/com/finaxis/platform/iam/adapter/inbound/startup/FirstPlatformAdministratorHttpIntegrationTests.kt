package com.finaxis.platform.iam.adapter.inbound.startup

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.TestRegulatoryPacks
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.ActiveOrganisationContextService
import com.finaxis.platform.iam.domain.BootstrapIdentities
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.CreateTenantDraftRequest
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.InitialAdminDto
import com.jayway.jsonpath.JsonPath
import org.jooq.DSLContext
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.util.UUID
import kotlin.test.assertEquals

private const val FIRST_SUBJECT = "a1111111-7190-4000-8000-000000000001"
private const val SECOND_SUBJECT = "a1111111-7190-4000-8000-000000000002"
private const val SUBJECTS = "$FIRST_SUBJECT, $SECOND_SUBJECT"

/**
 * Full-stack proof of #719: a database with no platform administrator, started with the setting,
 * has two who can act over HTTP. It uses only the property and a bearer token: the first one
 * removes the seeded bootstrap memberships of `FINAXIS-LOCAL` (#477), and the two together take a
 * tenant through the maker-checker approval one person cannot complete.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest(
    properties = ["finaxis.security.first-platform-administrators.subjects=$SUBJECTS"],
)
@AutoConfigureMockMvc
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class FirstPlatformAdministratorHttpIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val apiJsonCodec: ApiJsonCodec,
        private val dsl: DSLContext,
    ) {
        /** First, so that no other test has made a request as either identity. */
        @Test
        @Order(1)
        fun `selecting alone leaves the account invited, and the first request activates it`() {
            val context = selectPlatform(SECOND_SUBJECT)
            assertEquals("INVITED", value(STATUS_OF_SUBJECT, SECOND_SUBJECT))

            mockMvc
                .get("/api/v1/auth/me") {
                    with(bearer(SECOND_SUBJECT))
                    header(ActiveOrganisationContextService.HEADER, context)
                }.andExpect { status { isOk() } }

            assertEquals("ACTIVE", value(STATUS_OF_SUBJECT, SECOND_SUBJECT))
        }

        @Test
        fun `the named identity deprovisions the bootstrap tenant`() {
            val context = selectPlatform(FIRST_SUBJECT)

            act(FIRST_SUBJECT, context, "$LOCAL_TENANT/deprovision", REASON)
                .andExpect { status { isOk() } }

            assertEquals(0, count(ACTIVE_BOOTSTRAP_MEMBERSHIPS))
            BootstrapIdentities.USER_IDS.forEach { user ->
                mockMvc
                    .post("${ApiPaths.PLATFORM_USERS}/$user/deactivate") {
                        with(bearer(FIRST_SUBJECT))
                        header(ActiveOrganisationContextService.HEADER, context)
                        contentType = MediaType.APPLICATION_JSON
                        content = REASON
                    }.andExpect { status { isOk() } }
                assertEquals("DEACTIVATED", value(USER_STATUS, user))
            }
            assertEquals("ACTIVE", value(STATUS_OF_SUBJECT, FIRST_SUBJECT))
        }

        @Test
        fun `one identity drafts and submits a tenant and the other approves it`() {
            val maker = selectPlatform(FIRST_SUBJECT)
            val checker = selectPlatform(SECOND_SUBJECT)
            val tenant = draftTenant(maker)
            act(FIRST_SUBJECT, maker, "$tenant/submit", null).andExpect { status { isOk() } }
            act(FIRST_SUBJECT, maker, "$tenant/approve", null)
                .andExpect { status { isForbidden() } }

            act(SECOND_SUBJECT, checker, "$tenant/approve", null).andExpect {
                status { isAccepted() }
                jsonPath("$.status") { value("ACTIVE") }
            }
        }

        @Test
        fun `an unnamed subject with the same email and username is refused`() {
            selectPlatform(FIRST_SUBJECT)
            val account =
                dsl.fetchSingle(
                    "SELECT u.email, u.username FROM user_account u " +
                        "JOIN keycloak_identity_link l ON l.user_id = u.id WHERE l.subject = ?",
                    FIRST_SUBJECT,
                )

            mockMvc
                .post("/api/v1/auth/select-organisation") {
                    with(
                        jwt().jwt { token ->
                            token.subject(UUID.randomUUID().toString())
                            token.claim("email", account.get(0, String::class.java))
                            token.claim(
                                "preferred_username",
                                account.get(1, String::class.java),
                            )
                        },
                    )
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"organisation_id":"${PlatformOrganisation.ID}"}"""
                }.andExpect { status { isForbidden() } }
        }

        private fun selectPlatform(subject: String): String {
            val response =
                mockMvc
                    .post("/api/v1/auth/select-organisation") {
                        with(bearer(subject))
                        contentType = MediaType.APPLICATION_JSON
                        content = """{"organisation_id":"${PlatformOrganisation.ID}"}"""
                    }.andExpect { status { isOk() } }
                    .andReturn()
                    .response.contentAsString
            return JsonPath.read(response, "$.context_token")
        }

        private fun draftTenant(context: String): UUID {
            val code = "first-${uuidV7().toString().takeLast(8)}"
            val request =
                CreateTenantDraftRequest(
                    regulatoryPackCode = TestRegulatoryPacks.KENYA,
                    tenantCode = code,
                    displayName = "First Tenant",
                    legalName = "First Tenant Ltd",
                    registrationNumber = "REG-$code",
                    countryCode = "KE",
                    baseCurrencyCode = "KES",
                    timezone = "Africa/Nairobi",
                    admin =
                        InitialAdminDto(
                            email = "admin-$code@tenant.test",
                            username = "admin-$code",
                            displayName = "Initial Admin",
                            phoneE164 = "+254700000000",
                            sendApplicationInvite = false,
                        ),
                )
            val response =
                mockMvc
                    .post(ApiPaths.PLATFORM_TENANTS) {
                        with(bearer(FIRST_SUBJECT))
                        header(ActiveOrganisationContextService.HEADER, context)
                        contentType = MediaType.APPLICATION_JSON
                        content = apiJsonCodec.mapper.writeValueAsString(request)
                    }.andExpect { status { isCreated() } }
                    .andReturn()
                    .response.contentAsString
            return UUID.fromString(JsonPath.read(response, "$.organisation_id"))
        }

        private fun act(
            subject: String,
            context: String,
            path: String,
            body: String?,
        ): ResultActionsDsl =
            mockMvc.post("${ApiPaths.PLATFORM_TENANTS}/$path") {
                with(bearer(subject))
                header(ActiveOrganisationContextService.HEADER, context)
                body?.let {
                    contentType = MediaType.APPLICATION_JSON
                    content = it
                }
            }

        private fun bearer(subject: String) = jwt().jwt { it.subject(subject) }

        private fun count(sql: String): Int = dsl.fetchSingle(sql).get(0, Int::class.java)

        private fun value(
            sql: String,
            binding: Any,
        ): String = dsl.fetchSingle(sql, binding).get(0, String::class.java)

        private companion object {
            const val LOCAL_TENANT = "22222222-2222-2222-2222-222222222222"
            const val REASON = """{"reason":"Remove the seeded demo tenant."}"""
            const val STATUS_OF_SUBJECT =
                "SELECT u.status FROM user_account u JOIN keycloak_identity_link l " +
                    "ON l.user_id = u.id WHERE l.subject = ?"
            const val USER_STATUS = "SELECT status FROM user_account WHERE id = ?"
            const val ACTIVE_BOOTSTRAP_MEMBERSHIPS =
                "SELECT COUNT(*) FROM user_organisation_membership " +
                    "WHERE membership_status = 'ACTIVE' AND user_id IN " +
                    "('11111111-1111-1111-1111-111111111111', " +
                    "'dddddddd-dddd-dddd-dddd-dddddddddd01')"
        }
    }
