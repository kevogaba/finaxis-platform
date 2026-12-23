package com.finaxis.platform.common.jobs

import com.finaxis.platform.common.integration.IntegrationFailureKind
import org.jobrunr.jobs.Job
import org.jobrunr.jobs.filters.ElectStateFilter
import org.jobrunr.jobs.filters.JobServerFilter
import org.jobrunr.jobs.states.FailedState
import org.jobrunr.jobs.states.JobState
import org.jobrunr.jobs.states.StateName
import org.jobrunr.scheduling.exceptions.JobNotFoundException
import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration
import java.time.Instant
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

/**
 * How often and how soon a failed job runs again. The defaults give 20 retries over about three
 * days, so work survives a weekend outage.
 */
@ConfigurationProperties("finaxis.jobs.retry")
data class JobRetryProperties(
    /** Retries after the first attempt. */
    val maxRetries: Int = 20,
    /** The delay before the first retry; each later one waits three times as long. */
    val firstDelay: Duration = Duration.ofSeconds(FIRST_DELAY_SECONDS),
    /** The longest delay, also the longest an external service may ask for. */
    val maxDelay: Duration = Duration.ofHours(MAX_DELAY_HOURS),
) {
    init {
        require(maxRetries >= 0) { "finaxis.jobs.retry.max-retries must not be negative." }
        require(firstDelay.isPositive) { "finaxis.jobs.retry.first-delay must be positive." }
        require(maxDelay >= firstDelay) {
            "finaxis.jobs.retry.max-delay must not be shorter than first-delay."
        }
    }

    private companion object {
        const val FIRST_DELAY_SECONDS = 3L
        const val MAX_DELAY_HOURS = 6L
    }
}

/**
 * The one place that schedules a failed job's next attempt (ADR 0063, decision 8).
 *
 * JobRunr's own filters run first and leave two cases to this one: a [JobFailureException], and any
 * other failure once their ten retries are used. A rejected request, a failure marked do-not-retry
 * and a job whose code is gone stay `FAILED` for a person. So does a recurring job's plain failure,
 * because its next run takes over. The retries start again when a person runs a failed job again.
 *
 * The delay carries up to 20% jitter, so jobs that failed together do not return together, and is
 * never shorter than the service asked for.
 */
class JobRetryFilter(
    private val properties: JobRetryProperties,
    private val random: () -> Double = Random::nextDouble,
) : ElectStateFilter,
    JobServerFilter {
    override fun onProcessing(job: Job) {
        val failures = job.failuresSinceRequeue()
        ThreadLocalJobAttempts.begin(
            JobAttempt(number = failures + 1, last = failures >= properties.maxRetries),
        )
    }

    override fun onProcessingSucceeded(job: Job) = ThreadLocalJobAttempts.end()

    override fun onProcessingFailed(
        job: Job,
        exception: Exception,
    ) = ThreadLocalJobAttempts.end()

    override fun onStateElection(
        job: Job,
        newState: JobState,
    ) {
        if (newState !is FailedState || !isRetried(job, newState)) return
        val failures = job.failuresSinceRequeue()
        if (failures > properties.maxRetries) return
        job.scheduleAt(
            Instant.now().plus(delay(failures, newState.exception as? JobFailureException)),
            "Retry $failures of ${properties.maxRetries}",
        )
    }

    private fun isRetried(
        job: Job,
        failed: FailedState,
    ): Boolean =
        when (val failure = failed.exception) {
            is JobFailureException -> failure.kind.retryable
            is JobNotFoundException -> false
            else -> !failed.mustNotRetry() && job.recurringJobId.isEmpty
        }

    private fun delay(
        failures: Int,
        failure: JobFailureException?,
    ): Duration {
        val longest = properties.maxDelay.toMillis().toDouble()
        val backoff =
            min(properties.firstDelay.toMillis() * GROWTH.pow(failures - 1), longest)
        val asked =
            failure
                ?.takeIf { it.kind == IntegrationFailureKind.RATE_LIMITED }
                ?.retryAfter
                ?.toMillis()
                ?: 0
        val delay = maxOf(backoff, min(asked.toDouble(), longest))
        return Duration.ofMillis((delay * (1 + JITTER * random())).toLong())
    }

    private companion object {
        const val GROWTH = 3.0
        const val JITTER = 0.2
    }
}

/**
 * The failures since the job was last run again by a person. An automatic retry goes from `FAILED`
 * to `SCHEDULED`; a requeue goes straight from `FAILED` to `ENQUEUED`.
 */
private fun Job.failuresSinceRequeue(): Int {
    val states = jobStates.map { it.name }
    val requeued =
        states.indices.lastOrNull {
            it > 0 && states[it] == StateName.ENQUEUED && states[it - 1] == StateName.FAILED
        } ?: 0
    return states.drop(requeued).count { it == StateName.FAILED }
}
