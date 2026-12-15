package com.finaxis.platform.accounting.application.observability

import com.finaxis.platform.accounting.application.ledger.RateCheckOutcome
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micrometer.observation.ObservationRegistry
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * The rate-check counter (ADR 0054 decision 7): one counter, the closed outcome as its only tag,
 * and a mirror of the policy's outcome that is total.
 */
class ExchangeRateCheckTelemetryTests {
    private val registry = SimpleMeterRegistry()
    private val telemetry = AccountingTelemetry(registry, ObservationRegistry.NOOP)

    @Test
    fun `each outcome counts under the outcome tag alone`() {
        ExchangeRateCheckOutcome.entries.forEach { telemetry.exchangeRateCheck(it) }
        telemetry.exchangeRateCheck(ExchangeRateCheckOutcome.WITHIN)

        val meters =
            registry.meters.filter {
                it.id.name ==
                    "finaxis.accounting.exchange_rate.checks"
            }
        assertEquals(4, meters.size)
        meters.forEach {
            assertEquals(listOf("outcome"), it.id.tags.map { tag -> tag.key })
            assertEquals("{check}", it.id.baseUnit)
        }
        assertEquals(2.0, count("within"))
        assertEquals(1.0, count("outside"))
        assertEquals(1.0, count("missing"))
        assertEquals(1.0, count("not_enforced"))
    }

    @Test
    fun `the meter's outcomes mirror the policy's one for one`() {
        assertEquals(
            RateCheckOutcome.entries.map { it.name },
            RateCheckOutcome.entries.map { ExchangeRateCheckOutcome.of(it).name },
        )
        assertEquals(
            ExchangeRateCheckOutcome.entries.map { it.name },
            RateCheckOutcome.entries.map { it.name },
        )
    }

    private fun count(outcome: String) =
        registry
            .get("finaxis.accounting.exchange_rate.checks")
            .tag("outcome", outcome)
            .counter()
            .count()
}
