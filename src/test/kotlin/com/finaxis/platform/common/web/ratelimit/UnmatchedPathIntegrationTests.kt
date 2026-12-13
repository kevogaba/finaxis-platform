package com.finaxis.platform.common.web.ratelimit

import com.finaxis.platform.PostgresTestConfiguration
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request
import java.util.UUID

/**
 * A path no rate-limit rule names is bounded by the `unmatched` policy and then routed: the real
 * security chain and the real [RateLimitFilter] answer 401 to an anonymous caller (authentication
 * before existence) and 404 or 405 to an authenticated one, never `429` while the bucket holds.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class UnmatchedPathIntegrationTests {
    @Autowired private lateinit var mockMvc: MockMvc

    @Test
    fun `an anonymous request to an unknown API path is 401, not 404`() {
        mockMvc
            .request(HttpMethod.GET, "/api/v1/does-not-exist")
            .andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `an authenticated request to an unknown API path is a 404 problem`() {
        val response =
            mockMvc
                .request(HttpMethod.GET, "/api/v1/does-not-exist") { with(caller()) }
                .andReturn()
                .response
        assert(response.status == 404) { "was ${response.status}" }
        assert(response.contentType?.startsWith("application/problem+json") == true)
        assert(response.contentAsString.contains("\"code\":\"resource_not_found\""))
    }

    @Test
    fun `unnamed methods and paths outside the API are routed, never 429`() {
        val caller = caller()
        listOf(
            HttpMethod.TRACE to "/api/v1/tenant",
            HttpMethod.HEAD to "/api/v1/does-not-exist",
            HttpMethod.GET to "/does-not-exist",
        ).forEach { (method, path) ->
            val status =
                mockMvc
                    .request(method, path) { with(caller) }
                    .andReturn()
                    .response
                    .status
            assert(status in setOf(400, 404, 405)) { "$method $path was $status" }
        }
    }

    private fun caller() = jwt().jwt { token -> token.subject(UUID.randomUUID().toString()) }
}
