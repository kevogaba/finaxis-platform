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
import kotlin.test.assertFalse
import kotlin.test.assertIsNot
import kotlin.test.assertTrue

/**
 * `finaxis.rate-limit.enabled=false` starts the application without the limiter's Redis connection
 * and no request is limited, even past the capacity that the enabled context in
 * [RateLimitSwitchEnabledIntegrationTests] enforces with the same properties.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest(
    properties = [
        "finaxis.rate-limit.enabled=false",
        "finaxis.rate-limit.policies.unmatched.capacity=2",
        "finaxis.rate-limit.policies.unmatched.refill-tokens=2",
    ],
)
@AutoConfigureMockMvc
class RateLimitSwitchDisabledIntegrationTests(
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val beanFactory: ConfigurableListableBeanFactory,
    @Autowired private val rateLimiter: RateLimiterService,
) {
    @Test
    fun `no request is rate limited and the limiter opens no Redis connection`() {
        repeat(6) {
            mockMvc
                .request(HttpMethod.GET, "/does-not-exist") {
                    with(caller())
                }.andReturn()
                .response
                .let { response ->
                    assertEquals(404, response.status)
                    assertFalse(response.containsHeader("RateLimit-Limit"))
                }
        }
        assertFalse(beanFactory.containsSingleton("rateLimitRedisBackend"))
    }

    @Test
    fun `the limiter bean exists and admits a caller past the policy's capacity`() {
        assertIsNot<Bucket4jRateLimiterService>(rateLimiter)
        val policy = RateLimitPolicy(capacity = 1, refillTokens = 1)

        repeat(3) { assertTrue(rateLimiter.tryConsume(SUBJECT, policy).allowed) }
    }

    /** One authenticated caller for the whole test, so its bucket is the one being counted. */
    private fun caller() = jwt().jwt { token -> token.subject(SUBJECT) }

    private companion object {
        val SUBJECT: String = UUID.randomUUID().toString()
    }
}
