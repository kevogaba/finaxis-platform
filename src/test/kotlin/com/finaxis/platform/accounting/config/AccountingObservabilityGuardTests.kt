package com.finaxis.platform.accounting.config

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The runtime guard over accounting meters (ADR 0052, decision 2): a guarded meter carrying a tag
 * key outside the allow-list is refused, a guarded meter's distinct values per key are capped, and
 * every other meter is left alone.
 */
class AccountingObservabilityGuardTests {
    private val registry =
        SimpleMeterRegistry().apply {
            config().meterFilter(AccountingObservabilityGuard())
        }

    @Test
    fun `a guarded meter with an organisation_id tag is denied`() {
        val counter =
            registry.counter(
                POSTING_ATTEMPTS,
                "outcome",
                "posted",
                "organisation_id",
                UUID.randomUUID().toString(),
            )

        counter.increment()

        assertNull(registry.find(POSTING_ATTEMPTS).counter(), "the meter must not register")
        assertTrue(
            registry.meters.none { it.id.name.startsWith(ACCOUNTING_PREFIX) },
            "no accounting meter may register with a disallowed key",
        )
    }

    @Test
    fun `a guarded meter with only allow-listed keys is accepted`() {
        val tags = AccountingObservabilityGuard.ALLOWED_TAG_KEYS.flatMap { listOf(it, "value") }

        registry.counter(POSTING_ATTEMPTS, *tags.toTypedArray()).increment()
        registry.counter(LIFECYCLE_BUSINESS_DATE, "trigger", "scheduled").increment()

        assertEquals(1, registry.find(POSTING_ATTEMPTS).counters().size)
        assertEquals(1, registry.find(LIFECYCLE_BUSINESS_DATE).counters().size)
    }

    @Test
    fun `a key with more distinct values than the cap stops registering new meters`() {
        val cap = AccountingObservabilityGuard.MAX_DISTINCT_VALUES_PER_KEY

        repeat(cap + EXTRA_VALUES) { index ->
            registry.counter(CAPPED_METER, "reason", "value_$index").increment()
        }

        assertEquals(
            cap,
            registry.find(CAPPED_METER).counters().size,
            "only the first $cap distinct values of a key may register",
        )
    }

    @Test
    fun `an unrelated meter is never touched`() {
        repeat(AccountingObservabilityGuard.MAX_DISTINCT_VALUES_PER_KEY + EXTRA_VALUES) { index ->
            registry.counter(UNRELATED_METER, "organisation_id", "org_$index").increment()
        }

        assertEquals(
            AccountingObservabilityGuard.MAX_DISTINCT_VALUES_PER_KEY + EXTRA_VALUES,
            registry.find(UNRELATED_METER).counters().size,
        )
    }

    private companion object {
        const val ACCOUNTING_PREFIX = "finaxis.accounting."
        const val POSTING_ATTEMPTS = "finaxis.accounting.posting.attempts"
        const val LIFECYCLE_BUSINESS_DATE = "finaxis.lifecycle.business_date.advances"
        const val CAPPED_METER = "finaxis.accounting.test.capped"
        const val UNRELATED_METER = "finaxis.lifecycle.other.counted"
        const val EXTRA_VALUES = 6
    }
}
