package com.finaxis.platform.common.jobs

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import org.jobrunr.server.BackgroundJobServer
import org.jobrunr.spring.autoconfigure.JobRunrProperties
import org.jobrunr.storage.StorageProvider
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.availability.AvailabilityChangeEvent
import org.springframework.boot.availability.LivenessState
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.ApplicationContext
import org.springframework.context.SmartLifecycle
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Starts this instance's JobRunr worker again after it stopped itself (ADR 0063, decision 14).
 *
 * JobRunr's open-source worker shuts itself down when its heartbeat or its polling meets storage
 * errors, and never starts again: a short database outage would leave the instance serving
 * requests and running no background work until a restart. This check runs on a thread of its own,
 * asks the storage whether it answers, and only then starts the worker.
 *
 * It takes no part in the first start, which is JobRunr's at [ApplicationReadyEvent], and it stops
 * before the context destroys JobRunr, so it never revives a worker during shutdown. A paused
 * worker is left paused: [BackgroundJobServer.start] does nothing to one. An instance whose worker
 * is switched off (`jobrunr.background-job-server.enabled`) has nothing to supervise.
 *
 * A worker that will not start although the storage answers is past mending from inside. After
 * [START_FAILURES_BEFORE_BROKEN] such checks in a row the instance reports itself broken, so its
 * liveness probe fails and the orchestrator restarts it. An unreachable storage never does that: a
 * restart would not mend it.
 */
@Component
class JobRunrWorkerSupervisor(
    private val worker: ObjectProvider<BackgroundJobServer>,
    private val storage: StorageProvider,
    private val properties: JobWorkerSupervisorProperties,
    private val jobRunr: JobRunrProperties,
    private val context: ApplicationContext,
    registry: MeterRegistry,
) : SmartLifecycle {
    private val restarts =
        Counter
            .builder("finaxis.jobs.worker.restarts")
            .description("Times the stopped JobRunr worker of this instance was started again")
            .register(registry)

    @Volatile
    private var applicationReady = false
    private var checks: ScheduledExecutorService? = null
    private var startFailures = 0
    private var reportedBroken = false

    /** JobRunr starts its worker on this event; a worker found stopped later stopped itself. */
    @EventListener(ApplicationReadyEvent::class)
    fun onApplicationReady() {
        applicationReady = true
    }

    /** Starts the periodic check. */
    @Synchronized
    override fun start() {
        if (checks != null) return
        val interval = properties.checkInterval.toMillis()
        checks =
            Executors
                .newSingleThreadScheduledExecutor { task ->
                    Thread
                        .ofPlatform()
                        .name("job-worker-supervisor")
                        .daemon()
                        .unstarted(task)
                }.also {
                    it.scheduleWithFixedDelay(::check, interval, interval, TimeUnit.MILLISECONDS)
                }
    }

    /** Ends the periodic check and waits for one in progress, so none follows the shutdown. */
    @Synchronized
    override fun stop() {
        val running = checks ?: return
        checks = null
        running.shutdownNow()
        if (!running.awaitTermination(STOP_WAIT_SECONDS, TimeUnit.SECONDS)) {
            logger.warn("The job worker check did not end within {} s.", STOP_WAIT_SECONDS)
        }
    }

    @Synchronized
    override fun isRunning(): Boolean = checks != null

    /** One check: starts a worker that has stopped, once the storage answers. */
    internal fun check() {
        if (!jobRunr.workerEnabled || !applicationReady) return
        val server = worker.ifAvailable?.takeUnless { it.isRunning } ?: return
        // The executor would silently cancel every later check if one threw, and JobRunr wraps a
        // storage failure in types of its own.
        @Suppress("TooGenericExceptionCaught")
        try {
            storage.backgroundJobServers
        } catch (failure: Exception) {
            startFailures = 0
            report("the job storage does not answer", failure)
            return
        }
        start(server)
    }

    private fun start(server: BackgroundJobServer) {
        // As above: a throwing check would be the last one.
        @Suppress("TooGenericExceptionCaught")
        try {
            server.start()
            // Still not running means paused, which is somebody's decision and not a failure.
            if (server.isRunning) {
                restarts.increment()
                logger.warn("The JobRunr worker had stopped and was started again.")
                if (reportedBroken) announce(LivenessState.CORRECT)
            }
            startFailures = 0
        } catch (failure: Exception) {
            startFailures++
            report("it could not be started", failure)
            if (startFailures == START_FAILURES_BEFORE_BROKEN) announce(LivenessState.BROKEN)
        }
    }

    private fun announce(state: LivenessState) {
        reportedBroken = state == LivenessState.BROKEN
        AvailabilityChangeEvent.publish(context, this, state)
    }

    private fun report(
        reason: String,
        failure: Exception,
    ) = logger.error(
        "The JobRunr worker is stopped: {} ({}). No background job runs on this instance; the " +
            "next check is in {} s.",
        reason,
        failure.javaClass.simpleName,
        properties.checkInterval.toSeconds(),
    )

    private companion object {
        const val START_FAILURES_BEFORE_BROKEN = 3
        const val STOP_WAIT_SECONDS: Long = 15
        private val logger = LoggerFactory.getLogger(JobRunrWorkerSupervisor::class.java)
    }
}
