package com.finaxis.platform.accounting.application.observability

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micrometer.observation.ObservationRegistry
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** The revaluation-run counter (ADR 0055): one counter whose only tag is the closed outcome. */
class FxRevaluationTelemetryTests {
    private val registry = SimpleMeterRegistry()
    private val telemetry = AccountingTelemetry(registry, ObservationRegistry.NOOP)

    @Test
    fun `each outcome counts under the outcome tag alone`() {
        FxRevaluationOutcome.entries.forEach { telemetry.fxRevaluationRun(it) }
        telemetry.fxRevaluationRun(FxRevaluationOutcome.CURRENT)

        val meters =
            registry.meters.filter {
                it.id.name == "finaxis.accounting.fx_revaluation.runs"
            }
        assertEquals(2, meters.size)
        meters.forEach {
            assertEquals(listOf("outcome"), it.id.tags.map { tag -> tag.key })
            assertEquals("{run}", it.id.baseUnit)
        }
        assertEquals(1.0, count("adjusted"))
        assertEquals(2.0, count("current"))
    }

    private fun count(outcome: String) =
        registry
            .get("finaxis.accounting.fx_revaluation.runs")
            .tag("outcome", outcome)
            .counter()
            .count()
}
