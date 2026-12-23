package com.finaxis.platform.common.jobs

import io.micrometer.core.instrument.config.MeterFilter
import org.jobrunr.dashboard.JobRunrDashboardWebServer
import org.jobrunr.server.BackgroundJobServer
import org.jobrunr.spring.autoconfigure.JobRunrProperties
import org.jobrunr.spring.autoconfigure.JobRunrStarter
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.util.Optional

/**
 * Lets one image run with or without a job worker and dashboard, chosen when the container starts.
 *
 * `jobrunr.background-job-server.enabled` and `jobrunr.dashboard.enabled` are the switches, and
 * JobRunr reads them as bean conditions. Spring AOT freezes those when the image is built, so in a
 * container both beans always exist and JobRunr's own starter would start them whatever the
 * properties say: a worker on a web/API container, reported as disabled by its health indicator,
 * and in production a dashboard that shows job inputs without a login. No property separates
 * building the beans from starting them, so these beans apply the switches at run time.
 */
@Configuration(proxyBeanMethods = false)
class JobWorkerConfiguration {
    /** Replaces JobRunr's starter: the same one, given only what is switched on. */
    @Bean
    fun jobRunrStarter(
        worker: ObjectProvider<BackgroundJobServer>,
        dashboard: ObjectProvider<JobRunrDashboardWebServer>,
        properties: JobRunrProperties,
        dashboardProperties: JobDashboardProperties,
        retries: JobRetryProperties,
    ): JobRunrStarter {
        val login = properties.dashboard
        check(
            !login.isEnabled || !dashboardProperties.loginRequired ||
                (!login.username.isNullOrBlank() && !login.password.isNullOrBlank()),
        ) {
            "The JobRunr dashboard needs both FINAXIS_JOBS_DASHBOARD_USERNAME and " +
                "FINAXIS_JOBS_DASHBOARD_PASSWORD: without either one it is served with no login."
        }
        // JobRunr's properties set a retry count and a base, but no longest delay and no pause a
        // service asked for, and its starter takes no filter of ours.
        worker.ifAvailable?.setJobFilters(listOf(JobRetryFilter(retries)))
        return JobRunrStarter(
            Optional.ofNullable(worker.ifAvailable).filter { properties.workerEnabled },
            Optional.ofNullable(dashboard.ifAvailable).filter { login.isEnabled },
        )
    }

    /**
     * Keeps JobRunr's server metrics to the instances that run a worker, as JobRunr documents
     * them, and applies `jobrunr.background-job-server.metrics.enabled`, frozen like the rest. A
     * worker bean that was never started would report the heartbeat of a stopped worker.
     */
    @Bean
    fun jobWorkerMeterFilter(properties: JobRunrProperties): MeterFilter =
        MeterFilter.deny {
            it.name.startsWith(SERVER_METRICS) &&
                !(properties.workerEnabled && properties.backgroundJobServer.metrics.isEnabled)
        }

    private companion object {
        const val SERVER_METRICS = "jobrunr.background-job-server."
    }
}

/** Whether this process is meant to run background jobs (`FINAXIS_JOBS_WORKER_ENABLED`). */
internal val JobRunrProperties.workerEnabled: Boolean
    get() = backgroundJobServer.isEnabled
