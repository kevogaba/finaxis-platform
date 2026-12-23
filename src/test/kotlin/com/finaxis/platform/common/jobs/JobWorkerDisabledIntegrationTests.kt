package com.finaxis.platform.common.jobs

import com.finaxis.platform.PostgresRabbitTestConfiguration
import io.micrometer.core.instrument.MeterRegistry
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import kotlin.test.assertTrue

/** A web/API-only instance: no worker is wanted, so its absence is healthy and unmeasured. */
@Import(PostgresRabbitTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class JobWorkerDisabledIntegrationTests(
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val meters: MeterRegistry,
) {
    @Test
    fun `an instance without a worker is ready`() {
        listOf("readiness", "liveness").forEach {
            mockMvc.get("/actuator/health/$it").andExpect { status { isOk() } }
        }
        assertTrue(meters.meters.none { it.id.name.startsWith("jobrunr.background-job-server.") })
    }
}
