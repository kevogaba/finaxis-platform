package com.finaxis.platform.segregation

import com.finaxis.platform.common.web.ratelimit.RateLimitProperties
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * Every rate-limit policy is raised by [SegregationTest] (`Adjustments from reviews`, item 1).
 * A policy the annotation does not name keeps its default, and the default turns a probe into a
 * `429` that masks the answer; so this fails until the annotation raises every policy the
 * application declares.
 */
@SegregationTest
class SegregationRateLimitRuleTests(
    private val rateLimit: RateLimitProperties,
) {
    @Test
    fun `every rate-limit policy is raised by the segregation annotation`() {
        val lowered =
            rateLimit.policies.mapNotNull { (id, policy) ->
                val raised =
                    policy.capacity >= SEGREGATION_RATE_LIMIT &&
                        policy.refillTokens >= SEGREGATION_RATE_LIMIT
                if (raised) null else id.externalId
            }

        assertThat(lowered)
            .describedAs(
                "rate-limit policies below $SEGREGATION_RATE_LIMIT in the segregation context; " +
                    "add capacity and refill-tokens for each to SegregationTest's properties",
            ).isEmpty()
    }
}
