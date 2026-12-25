package com.finaxis.platform.common.web.ratelimit

import com.finaxis.platform.common.web.ratelimit.RateLimitConfiguration.RateLimitRedisBackend
import io.github.bucket4j.distributed.proxy.ProxyManager
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.ObjectProvider
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** `finaxis.rate-limit.enabled` is read by the bean method when the application starts. */
class RateLimitConfigurationTests {
    private val backends = mock<ObjectProvider<RateLimitRedisBackend>>()

    @Test
    fun `the enabled limiter keeps its buckets in Redis`() {
        val backend = mock<RateLimitRedisBackend>()
        whenever(backend.proxyManager).thenReturn(mock<ProxyManager<String>>())
        whenever(backends.getObject()).thenReturn(backend)

        assertIs<Bucket4jRateLimiterService>(limiter(enabled = true))
    }

    @Test
    fun `the disabled limiter admits everything and never asks for its Redis connection`() {
        val policy = RateLimitPolicy(capacity = 1, refillTokens = 1)
        val limiter = limiter(enabled = false)

        repeat(3) {
            assertEquals(
                RateLimitDecision(true, 1, 1, Duration.ZERO, Duration.ZERO),
                limiter.tryConsume("caller", policy),
            )
        }
        verifyNoInteractions(backends)
    }

    private fun limiter(enabled: Boolean): RateLimiterService =
        RateLimitConfiguration().rateLimiterService(RateLimitProperties(enabled), backends)
}
