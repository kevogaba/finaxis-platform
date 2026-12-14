package com.finaxis.platform.iam.adapter.inbound.security

import com.finaxis.platform.PostgresRabbitTestConfiguration
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get

/**
 * The document and the UI are separate switches: with only the document on, `/v3/api-docs` is
 * served (a client generator or a linter needs nothing more) and `/scalar` is refused.
 */
@Import(PostgresRabbitTestConfiguration::class)
@SpringBootTest(
    properties = [
        "finaxis.security.api-docs.enabled=true",
        "finaxis.security.api-docs.scalar-enabled=false",
        "finaxis.security.api-docs.public-access-enabled=true",
    ],
)
@AutoConfigureMockMvc
class ApiDocsScalarDisabledSecurityIntegrationTests(
    @Autowired private val mockMvc: MockMvc,
) {
    @Test
    fun `the document is served and the scalar page is refused`() {
        mockMvc.get("/v3/api-docs").andExpect { status { isOk() } }
        mockMvc.get("/scalar").andExpect { status { isUnauthorized() } }
    }
}
