package com.finaxis.platform.common.outbox

import com.finaxis.platform.PostgresTestConfiguration
import io.micrometer.core.instrument.MeterRegistry
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import kotlin.test.assertNotNull

/**
 * The library meters that the alerts in `docs/operations/background-jobs.md` read exist under the
 * names and tags written there, so an upgrade that renames one fails here and not in silence.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class AlertMetricsIntegrationTests(
    private val registry: MeterRegistry,
) {
    @ParameterizedTest
    @ValueSource(
        strings = [
            "outbox.cluster.partitions.unassigned",
            "outbox.instance.records.overdue.age",
            "outbox.metrics.collection.last.success.timestamp",
        ],
    )
    fun `the outbox gauges exist`(name: String) {
        assertNotNull(registry.find(name).gauge(), name)
    }

    @Test
    fun `failed outbox records are counted`() {
        assertNotNull(
            registry.find("outbox.records").tag("outbox.record.status", "failed").gauge(),
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["keycloakAdmin", "smtp", "documentUpload", "documentDownload"])
    fun `each limit on calls reports its free places`(bulkhead: String) {
        assertNotNull(
            registry
                .find("resilience4j.bulkhead.available.concurrent.calls")
                .tag("name", bulkhead)
                .gauge(),
            bulkhead,
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["keycloakAdmin", "smtp", "documentStore"])
    fun `each integration's circuit reports its state`(integration: String) {
        for (state in listOf("open", "half_open")) {
            assertNotNull(
                registry
                    .find("resilience4j.circuitbreaker.state")
                    .tags("name", integration, "state", state)
                    .gauge(),
                "$integration $state",
            )
        }
    }
}
