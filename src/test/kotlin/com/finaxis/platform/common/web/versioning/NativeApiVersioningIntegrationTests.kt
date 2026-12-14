package com.finaxis.platform.common.web.versioning

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.web.ratelimit.RateLimitPolicyId
import com.finaxis.platform.common.web.ratelimit.RateLimitProperties
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping
import java.util.UUID

/**
 * Spring's native path-segment API versioning, through the real security chain, rate limiter and
 * dispatcher: `v1` routes as before, any other version is a 400 problem, and every path outside
 * `/api/` is untouched by versioning.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class NativeApiVersioningIntegrationTests {
    @Autowired private lateinit var mockMvc: MockMvc

    @Autowired private lateinit var properties: RateLimitProperties

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private lateinit var handlerMapping: RequestMappingHandlerMapping

    @Test
    fun `a v1 GET resolves to its controller and answers its own status`() {
        val response = call(HttpMethod.GET, "/api/v1/tenant")

        // A caller with no active tenant is refused by the service, which proves the handler ran.
        assertThat(response.status).isEqualTo(403)
        assertThat(response.contentAsString).contains("\"code\":\"forbidden\"")
    }

    @Test
    fun `a v1 POST resolves to its controller and reaches validation`() {
        val response =
            mockMvc
                .request(HttpMethod.POST, "/api/v1/auth/select-organisation") {
                    with(caller())
                    contentType = MediaType.APPLICATION_JSON
                    content = "{}"
                }.andReturn()
                .response

        assertThat(response.status).isEqualTo(400)
        assertThat(response.contentAsString).contains("\"code\":\"validation_failed\"")
    }

    @Test
    fun `an unsupported or malformed version is a 400 problem naming the code`() {
        listOf(
            "/api/v2/tenant",
            "/api/vX/tenant",
            "/api/1/tenant",
            "/api/x1/tenant",
            "/api/V1/tenant",
            "/api/v01/tenant",
            "/api/v01/tenant/audit-events/export",
            "/api/tenant/branches",
        ).forEach { path ->
            val response = call(HttpMethod.GET, path)

            assertThat(response.status).describedAs(path).isEqualTo(400)
            assertThat(
                response.contentType,
            ).describedAs(path).startsWith("application/problem+json")
            assertThat(response.contentAsString)
                .describedAs(path)
                .contains("\"code\":\"unsupported_api_version\"")
        }
    }

    @Test
    fun `a path too short to hold a version and a resource is a 404, never a version error`() {
        assertThat(call(HttpMethod.GET, "/api/tenant").status).isEqualTo(404)
        assertThat(call(HttpMethod.GET, "/api/").status).isEqualTo(404)
    }

    @Test
    fun `an unsupported version is charged to the unmatched bucket, not a named policy`() {
        val limits = properties.policies
        val unsupported = call(HttpMethod.GET, "/api/v2/tenant")
        val supported = call(HttpMethod.GET, "/api/v1/tenant")

        assertThat(unsupported.getHeader("RateLimit-Limit"))
            .isEqualTo(limits.getValue(RateLimitPolicyId.UNMATCHED).capacity.toString())
        assertThat(supported.getHeader("RateLimit-Limit"))
            .isEqualTo(limits.getValue(RateLimitPolicyId.TENANT_READ).capacity.toString())
        assertThat(unsupported.status).isNotEqualTo(429)
    }

    @Test
    fun `an unsupported version of a write is refused before the controller runs`() {
        val response = call(HttpMethod.POST, "/api/v2/auth/select-organisation")

        assertThat(response.status).isEqualTo(400)
        assertThat(response.contentAsString).contains("\"code\":\"unsupported_api_version\"")
    }

    @Test
    fun `an anonymous caller meets authentication first, whatever the version`() {
        mockMvc.request(HttpMethod.GET, "/api/v2/tenant").andExpect { status { isUnauthorized() } }
        mockMvc.request(HttpMethod.GET, "/api/v1/tenant").andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `unknown paths are still a 404 and the version rule does not reach them`() {
        assertThat(call(HttpMethod.GET, "/nope").status).isEqualTo(404)
        assertThat(call(HttpMethod.GET, "/api/v1/does-not-exist").status).isEqualTo(404)
        assertThat(call(HttpMethod.GET, "/api").status).isEqualTo(404)
        assertThat(call(HttpMethod.GET, "/api/v1").status).isEqualTo(404)
    }

    @Test
    fun `operational and documentation paths are not versioned`() {
        assertThat(call(HttpMethod.GET, "/v3/api-docs").status).isEqualTo(200)
        // The test context has no broker or mail server, so health may be DOWN (503): what matters
        // is that the answer is the actuator's, not a versioning refusal.
        val health = call(HttpMethod.GET, "/actuator/health")
        assertThat(health.status).isIn(200, 503)
        assertThat(health.contentAsString).doesNotContain("unsupported_api_version")
        mockMvc.request(HttpMethod.GET, "/scalar").andExpect { status { isOk() } }
        mockMvc
            .request(HttpMethod.GET, "/.well-known/oauth-protected-resource")
            .andExpect { status { isOk() } }
    }

    @Test
    fun `every mapping under api carries the v1 version condition`() {
        val unversioned =
            handlerMapping.handlerMethods
                .filterKeys { mapping ->
                    mapping.pathPatternsCondition
                        ?.patternValues
                        .orEmpty()
                        .any { it.startsWith("/api/") }
                }.filterKeys { it.versionCondition == null }
                .values
                .filter { it.beanType.name.startsWith("com.finaxis.platform.") }
                .filterNot {
                    it.beanType.name.contains(
                        ".test",
                    ) || it.beanType.name.contains("Test")
                }

        assertThat(unversioned).isEmpty()
    }

    private fun call(
        method: HttpMethod,
        path: String,
    ) = mockMvc.request(method, path) { with(caller()) }.andReturn().response

    private fun caller() = jwt().jwt { token -> token.subject(UUID.randomUUID().toString()) }
}
