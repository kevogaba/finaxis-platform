package com.finaxis.platform.common.jobs

import com.finaxis.platform.common.integration.IntegrationFailureKind
import org.springframework.stereotype.Component

/** Tells a job handler which attempt it is running, so it knows what a failure now means. */
fun interface JobAttempts {
    /** The attempt running on this thread; outside a job, the first and last one. */
    fun current(): JobAttempt
}

/**
 * One run of a job. [number] counts from 1 and starts again when a person runs a failed job again.
 * [last] is true when no automatic retry follows, whatever the failure.
 */
data class JobAttempt(
    val number: Int,
    val last: Boolean,
) {
    /** Whether a failure of [kind] in this attempt ends the job. */
    fun endsWith(kind: IntegrationFailureKind): Boolean = last || !kind.retryable

    /**
     * Whether a failure of [kind] in this attempt belongs in the audit log: the first and the
     * final one do (ADR 0063, decision 13). The attempts between are a metric.
     */
    fun isAudited(kind: IntegrationFailureKind): Boolean = number == 1 || endsWith(kind)
}

/** Reads the attempt that [JobRetryFilter] noted when JobRunr started the job on this thread. */
@Component
class ThreadLocalJobAttempts : JobAttempts {
    override fun current(): JobAttempt = running.get() ?: OUTSIDE_A_JOB

    internal companion object {
        private val OUTSIDE_A_JOB = JobAttempt(number = 1, last = true)
        private val running = ThreadLocal<JobAttempt>()

        /** Notes that [attempt] starts on this thread. */
        fun begin(attempt: JobAttempt) = running.set(attempt)

        /** Forgets this thread's attempt. */
        fun end() = running.remove()
    }
}
