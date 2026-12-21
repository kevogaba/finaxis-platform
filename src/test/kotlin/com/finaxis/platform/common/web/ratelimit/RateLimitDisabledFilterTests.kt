package com.finaxis.platform.common.web.ratelimit

import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.api.ApiProblemFactory
import com.finaxis.platform.common.web.api.ApiProblemWriter
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * With `finaxis.rate-limit.enabled=false` the filter passes every request through and never asks
 * the limiter, so a limiter that would refuse everything cannot affect a request.
 *
 * This is the AOT path: in an image built with the default `true` the filter bean exists, and
 * `enabled=false` at runtime must still pass every request through. The integration counterpart
 * is `RateLimitSwitchDisabledIntegrationTests`.
 */
class RateLimitDisabledFilterTests {
    @Test
    fun `a disabled filter never consults the limiter and passes every request through`() {
        var limiterCalls = 0
        val limiter =
            RateLimiterService { _, _ ->
                limiterCalls++
                error("the limiter must not be consulted when disabled")
            }
        val filter =
            RateLimitFilter(
                properties = RateLimitProperties(enabled = false),
                keyResolver = RateLimitKeyResolver(),
                rateLimiter = limiter,
                clock = Clock.fixed(Instant.parse("2026-07-06T08:00:00Z"), ZoneOffset.UTC),
                problemWriter = ApiProblemWriter(ApiProblemFactory(), ApiJsonCodec()),
            )

        repeat(5) {
            val request = MockHttpServletRequest("GET", "/api/v1/tenant")
            request.remoteAddr = "203.0.113.10"
            val response = MockHttpServletResponse()
            val chain = MockFilterChain()

            filter.doFilter(request, response, chain)

            assertNotNull(chain.request, "the chain must receive the request")
            assertEquals(200, response.status)
        }
        assertEquals(0, limiterCalls)
    }
}
