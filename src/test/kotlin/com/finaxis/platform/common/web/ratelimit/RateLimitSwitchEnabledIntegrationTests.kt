package com.finaxis.platform.common.web.ratelimit

import com.finaxis.platform.PostgresTestConfiguration
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The enabled counterpart of [RateLimitSwitchDisabledIntegrationTests] with the same properties:
 * the limiter holds its Redis connection, and the authenticated caller's bucket refuses the third
 * request.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest(
    properties = [
        "finaxis.rate-limit.enabled=true",
        "finaxis.rate-limit.policies.unmatched.capacity=2",
        "finaxis.rate-limit.policies.unmatched.refill-tokens=2",
    ],
)
@AutoConfigureMockMvc
class RateLimitSwitchEnabledIntegrationTests(
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val beanFactory: ConfigurableListableBeanFactory,
) {
    @Test
    fun `the enabled limiter answers the third authenticated request with 429`() {
        assertTrue(beanFactory.containsSingleton("rateLimitRedisBackend"))
        val responses =
            (1..3).map {
                mockMvc
                    .request(HttpMethod.GET, "/does-not-exist") {
                        with(caller())
                    }.andReturn()
                    .response
            }
        assertEquals("2", responses.first().getHeader("RateLimit-Limit"), "the unmatched policy")
        val statuses = responses.map { it.status }
        assertEquals(listOf(404, 404, 429), statuses)
    }

    /** One authenticated caller for the whole test, so its bucket is the one being counted. */
    private fun caller() = jwt().jwt { token -> token.subject(SUBJECT) }

    private companion object {
        val SUBJECT: String = UUID.randomUUID().toString()
    }
}
