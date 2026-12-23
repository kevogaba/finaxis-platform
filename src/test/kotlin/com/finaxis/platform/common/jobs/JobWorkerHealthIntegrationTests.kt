package com.finaxis.platform.common.jobs

import com.finaxis.platform.PostgresRabbitTestConfiguration
import io.micrometer.core.instrument.MeterRegistry
import org.awaitility.Awaitility.await
import org.jobrunr.server.BackgroundJobServer
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import java.time.Duration
import kotlin.test.assertEquals

/** What an orchestrator sees of an instance whose job worker stops: not ready, still alive. */
@Import(PostgresRabbitTestConfiguration::class)
@SpringBootTest(
    properties = [
        "jobrunr.background-job-server.enabled=true",
        "jobrunr.background-job-server.poll-interval-in-seconds=5",
        "finaxis.jobs.worker-supervisor.check-interval=1h",
    ],
)
@AutoConfigureMockMvc
class JobWorkerHealthIntegrationTests(
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val worker: BackgroundJobServer,
    @Autowired private val supervisor: JobRunrWorkerSupervisor,
    @Autowired private val meters: MeterRegistry,
) {
    @Test
    fun `a stopped worker takes the instance out of service until the supervisor starts it`() {
        await().atMost(Duration.ofSeconds(30)).until { worker.isRunning }
        assertProbes(readiness = 200, liveness = 200)

        worker.stop()
        assertProbes(readiness = 503, liveness = 200)

        supervisor.check()
        assertProbes(readiness = 200, liveness = 200)
        assertEquals(
            1,
            meters.find("jobrunr.background-job-server.last-heartbeat").gauges().size,
        )
    }

    private fun assertProbes(
        readiness: Int,
        liveness: Int,
    ) = assertEquals(
        readiness to liveness,
        status("/actuator/health/readiness") to status("/actuator/health/liveness"),
    )

    private fun status(path: String) =
        mockMvc
            .get(path)
            .andReturn()
            .response.status
}
