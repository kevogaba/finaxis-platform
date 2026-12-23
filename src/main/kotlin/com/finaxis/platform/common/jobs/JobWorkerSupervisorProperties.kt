package com.finaxis.platform.common.jobs

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/** How often [JobRunrWorkerSupervisor] checks that this instance's job worker is running. */
@ConfigurationProperties(prefix = "finaxis.jobs.worker-supervisor")
data class JobWorkerSupervisorProperties(
    val checkInterval: Duration = Duration.ofSeconds(DEFAULT_CHECK_INTERVAL_SECONDS),
) {
    init {
        require(checkInterval >= Duration.ofSeconds(1)) {
            "finaxis.jobs.worker-supervisor.check-interval must be at least 1s"
        }
    }

    private companion object {
        const val DEFAULT_CHECK_INTERVAL_SECONDS: Long = 10
    }
}
