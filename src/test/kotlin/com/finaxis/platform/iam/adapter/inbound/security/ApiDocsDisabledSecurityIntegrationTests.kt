package com.finaxis.platform.iam.adapter.inbound.security

import com.finaxis.platform.PostgresRabbitTestConfiguration
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import kotlin.test.assertEquals

/**
 * `finaxis.security.api-docs.enabled=false` (production's default) takes the OpenAPI document and
 * the Scalar UI away from every caller, even with public access on, and the strict CSP the
 * deployment configured stays in force because no Scalar page is served for the relaxed one.
 */
@Import(PostgresRabbitTestConfiguration::class)
@SpringBootTest(
    properties = [
        "finaxis.security.api-docs.enabled=false",
        "finaxis.security.api-docs.public-access-enabled=true",
        "finaxis.security.headers.content-security-policy=default-src 'none'",
    ],
)
@AutoConfigureMockMvc
class ApiDocsDisabledSecurityIntegrationTests(
    @Autowired private val mockMvc: MockMvc,
) {
    @Test
    fun `the document and scalar are refused to an anonymous caller although access is public`() {
        mockMvc.get("/v3/api-docs").andExpect { status { isUnauthorized() } }
        mockMvc.get("/v3/api-docs.json").andExpect { status { isUnauthorized() } }
        mockMvc.get("/scalar").andExpect { status { isUnauthorized() } }
        mockMvc.get("/swagger-ui/index.html").andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `an authenticated caller is refused the document in both representations`() {
        listOf("/v3/api-docs", "/v3/api-docs.json", "/v3/api-docs.yaml", "/v3/api-docs/x")
            .forEach { path ->
                mockMvc
                    .get(path) { with(jwt()) }
                    .andExpect { status { isForbidden() } }
            }
    }

    @Test
    fun `the strict configured policy stays because no scalar page is served`() {
        val policy =
            mockMvc
                .get("/actuator/health")
                .andExpect { status { isOk() } }
                .andReturn()
                .response
                .getHeader("Content-Security-Policy")

        assertEquals("default-src 'none'", policy)
    }

    @Test
    fun `health stays public`() {
        mockMvc.get("/actuator/health").andExpect { status { isOk() } }
        mockMvc.get("/actuator/health").andExpect { header().exists("X-Request-Id") }
    }
}
