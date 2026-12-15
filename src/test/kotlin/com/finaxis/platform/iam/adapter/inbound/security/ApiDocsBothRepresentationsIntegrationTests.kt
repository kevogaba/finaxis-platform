package com.finaxis.platform.iam.adapter.inbound.security

import com.finaxis.platform.PostgresRabbitTestConfiguration
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import kotlin.test.assertTrue

/**
 * With the documentation switched on, the OpenAPI document is served in both representations,
 * JSON at `/v3/api-docs` and YAML at `/v3/api-docs.yaml`, and the same switch governs both.
 */
@Import(PostgresRabbitTestConfiguration::class)
@SpringBootTest(
    properties = [
        "finaxis.security.api-docs.enabled=true",
        "finaxis.security.api-docs.public-access-enabled=true",
    ],
)
@AutoConfigureMockMvc
class ApiDocsBothRepresentationsIntegrationTests(
    @Autowired private val mockMvc: MockMvc,
) {
    @Test
    fun `the document is served as json`() {
        val body =
            mockMvc
                .get("/v3/api-docs")
                .andExpect {
                    status { isOk() }
                    content { contentTypeCompatibleWith("application/json") }
                }.andReturn()
                .response
                .contentAsString

        assertTrue(body.trimStart().startsWith("{") && "\"openapi\"" in body)
    }

    @Test
    fun `the json alias is allowed through and forwarded to the document`() {
        // MockMvc records a forward instead of following it, so the target is what is asserted.
        mockMvc
            .get("/v3/api-docs.json")
            .andExpect {
                status { isOk() }
                forwardedUrl("/v3/api-docs")
            }
    }

    @Test
    fun `scalar is given a relative document url`() {
        val page =
            mockMvc
                .get("/scalar")
                .andReturn()
                .response.contentAsString

        assertTrue("\"url\":\"/v3/api-docs\"" in page, page.take(300))
    }

    @Test
    fun `the document is served as yaml`() {
        val body =
            mockMvc
                .get("/v3/api-docs.yaml")
                .andExpect { status { isOk() } }
                .andReturn()
                .response
                .contentAsString

        assertTrue(body.lineSequence().any { it.startsWith("openapi:") }, body.take(200))
    }
}
