package com.finaxis.platform.common.jobs

import com.finaxis.platform.common.integration.IntegrationException
import com.finaxis.platform.common.integration.IntegrationFailureKind
import org.awaitility.Awaitility.await
import org.jobrunr.jobs.Job
import org.jobrunr.jobs.JobDetails
import org.jobrunr.jobs.lambdas.JobRequest
import org.jobrunr.jobs.lambdas.JobRequestHandler
import org.jobrunr.jobs.mappers.JobMapper
import org.jobrunr.jobs.states.EnqueuedState
import org.jobrunr.jobs.states.FailedState
import org.jobrunr.jobs.states.ScheduledState
import org.jobrunr.jobs.states.StateName
import org.jobrunr.scheduling.JobRequestScheduler
import org.jobrunr.server.BackgroundJobServer
import org.jobrunr.server.BackgroundJobServerConfiguration
import org.jobrunr.server.JobActivator
import org.jobrunr.storage.InMemoryStorageProvider
import org.jobrunr.utils.mapper.jackson3.Jackson3JsonMapper
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** When a failed job runs again: by the failure's kind, for about three days, once per failure. */
class JobRetryFilterTests {
    private val filter = JobRetryFilter(JobRetryProperties()) { 0.0 }

    @Test
    fun `the delays grow from three seconds to six hours and end after about three days`() {
        val job = job()
        val delays = generateSequence { job.failedDelay(unavailable()) }.toList()

        assertEquals(20, delays.size)
        assertEquals(listOf(3L, 9, 27, 81, 243), delays.take(5).map { it.toSeconds() })
        assertEquals(Duration.ofHours(6), delays.last())
        assertTrue(delays.fold(Duration.ZERO, Duration::plus) > Duration.ofDays(3))
        assertEquals(StateName.FAILED, job.state)
    }

    @Test
    fun `the jitter adds up to a fifth so that jobs do not return together`() {
        val jittered = JobRetryFilter(JobRetryProperties()) { 1.0 }

        val delay = job().failedDelay(unavailable(), jittered)

        assertEquals(3_600, delay?.toMillis())
    }

    @Test
    fun `a rate limited job waits as long as it was told, up to the longest delay`() {
        val told = failure(IntegrationFailureKind.RATE_LIMITED, Duration.ofMinutes(10))
        val tooLong = failure(IntegrationFailureKind.RATE_LIMITED, Duration.ofDays(9))

        assertEquals(Duration.ofMinutes(10), job().failedDelay(told))
        assertEquals(Duration.ofHours(6), job().failedDelay(tooLong))
    }

    @Test
    fun `only a kind that can change by itself is retried`() {
        val retried =
            IntegrationFailureKind.entries.filter { job().failedDelay(failure(it)) != null }

        assertEquals(IntegrationFailureKind.entries.filter { it.retryable }, retried)
        assertFalse(IntegrationFailureKind.REJECTED in retried)
    }

    @Test
    fun `a plain failure is retried too, unless a recurring job repeats it anyway`() {
        assertEquals(3, job().failedDelay(IllegalStateException())?.toSeconds())
        val recurring = job().apply { setRecurringJobId("nightly") }
        assertEquals(null, recurring.failedDelay(IllegalStateException()))
    }

    @Test
    fun `running a failed job again by hand gives it all its retries again`() {
        val job = job()
        do {
            val delay = job.failedDelay(unavailable())
        } while (delay != null)
        filter.onProcessing(job)
        assertTrue(ThreadLocalJobAttempts().current().last)

        job.enqueue()
        filter.onProcessing(job)

        assertEquals(JobAttempt(number = 1, last = false), ThreadLocalJobAttempts().current())
        assertEquals(3, job.failedDelay(unavailable())?.toSeconds())
        filter.onProcessingSucceeded(job)
    }

    @Test
    fun `the first and the final failure are audited and a rejection is always final`() {
        val kind = IntegrationFailureKind.UNAVAILABLE
        assertTrue(JobAttempt(1, last = false).isAudited(kind))
        assertFalse(JobAttempt(2, last = false).isAudited(kind))
        assertTrue(JobAttempt(21, last = true).isAudited(kind))
        assertTrue(JobAttempt(2, last = false).endsWith(IntegrationFailureKind.REJECTED))
        assertEquals(JobAttempt(1, last = true), ThreadLocalJobAttempts().current())
    }

    @Test
    fun `the settings refuse a schedule that cannot work`() {
        assertThrows<IllegalArgumentException> { JobRetryProperties(maxRetries = -1) }
        assertThrows<IllegalArgumentException> { JobRetryProperties(firstDelay = Duration.ZERO) }
        assertThrows<IllegalArgumentException> {
            JobRetryProperties(firstDelay = Duration.ofHours(7))
        }
    }

    /** The proof on JobRunr itself: its own filters run first and must leave the job to ours. */
    @Test
    fun `a real JobRunr server retries by our schedule and stops at the last attempt`() {
        val seen = mutableListOf<JobAttempt>()
        val handler =
            ProbeHandler {
                seen += ThreadLocalJobAttempts().current()
                throw unavailable()
            }

        val job = runToTheEnd(handler, retries = 2)

        assertEquals(
            listOf(JobAttempt(1, false), JobAttempt(2, false), JobAttempt(3, true)),
            seen,
        )
        val scheduled = job.jobStates.filterIsInstance<ScheduledState>()
        assertEquals(listOf("Retry 1 of 2", "Retry 2 of 2"), scheduled.map { it.reason })
        assertEquals(StateName.FAILED, job.state)
    }

    @Test
    fun `a real JobRunr server runs a rejected job once`() {
        var runs = 0
        val handler =
            ProbeHandler {
                runs++
                throw failure(IntegrationFailureKind.REJECTED)
            }

        val job = runToTheEnd(handler, retries = 2)

        assertEquals(1, runs)
        assertIs<FailedState>(job.jobStates.last())
    }

    private fun runToTheEnd(
        handler: ProbeHandler,
        retries: Int,
    ): Job {
        val storage =
            InMemoryStorageProvider().apply { setJobMapper(JobMapper(Jackson3JsonMapper())) }
        val activator =
            object : JobActivator {
                override fun <T : Any> activateJob(type: Class<T>): T = type.cast(handler)
            }
        val server =
            BackgroundJobServer(
                storage,
                Jackson3JsonMapper(),
                activator,
                BackgroundJobServerConfiguration
                    .usingStandardBackgroundJobServerConfiguration()
                    .andPollInterval(Duration.ofMillis(200))
                    // By default a job counts as lost once the test JVM pauses for four polls.
                    .andServerTimeoutPollIntervalMultiplicand(PAUSE_POLLS)
                    .andWorkerCount(1),
            )
        val properties = JobRetryProperties(maxRetries = retries, firstDelay = SHORT)
        server.setJobFilters(listOf(JobRetryFilter(properties)))
        server.start()
        try {
            val id = UUID.randomUUID()
            JobRequestScheduler(storage).enqueue(id, ProbeRequest())
            await().atMost(Duration.ofSeconds(30)).until {
                val job = storage.getJobById(id)
                (job.state == StateName.FAILED && job.jobStates.none { it is ScheduledState }) ||
                    job.jobStates.count { it is FailedState } > retries
            }
            Thread.sleep(QUIET_MILLIS)
            return storage.getJobById(id)
        } finally {
            server.stop()
        }
    }

    private fun job() = Job(JobDetails(ProbeRequest()), EnqueuedState())

    /** Fails [this] with [failure] and answers how long it then waits, or null when it stays. */
    private fun Job.failedDelay(
        failure: Exception,
        with: JobRetryFilter = filter,
    ): Duration? {
        failed("failed", failure)
        val before = Instant.now()
        with.onStateElection(this, jobStates.last())
        val scheduled = jobStates.last() as? ScheduledState ?: return null
        val wait = Duration.between(before, scheduled.scheduledAt)
        return Duration.ofMillis((wait.toMillis() / ROUND) * ROUND)
    }

    private fun unavailable() = failure(IntegrationFailureKind.UNAVAILABLE)

    private fun failure(
        kind: IntegrationFailureKind,
        retryAfter: Duration? = null,
    ) = JobFailureException("safe", TestFailure(kind, retryAfter))

    private class TestFailure(
        kind: IntegrationFailureKind,
        retryAfter: Duration?,
    ) : IntegrationException(kind, "secret text", null, retryAfter)

    private companion object {
        val SHORT: Duration = Duration.ofMillis(200)
        const val PAUSE_POLLS = 300
        const val QUIET_MILLIS = 1_000L
        const val ROUND = 100
    }
}

/** A job that runs whatever its handler was given. */
class ProbeRequest : JobRequest {
    override fun getJobRequestHandler(): Class<ProbeHandler> = ProbeHandler::class.java
}

/** Handles [ProbeRequest] with [action]. */
class ProbeHandler(
    private val action: () -> Unit,
) : JobRequestHandler<ProbeRequest> {
    override fun run(jobRequest: ProbeRequest) = action()
}
