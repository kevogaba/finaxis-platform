package com.finaxis.platform.common.jobs

import org.jobrunr.jobs.Job
import org.jobrunr.jobs.states.FailedState
import org.jobrunr.jobs.states.StateName
import org.jobrunr.storage.Page
import org.jobrunr.storage.Paging.OffsetBasedPage
import org.jobrunr.storage.StorageProvider
import org.springframework.stereotype.Component
import java.time.Instant
import java.util.UUID

/** A background job whose retries have ended. It carries no request data and no message. */
data class FailedJob(
    val id: UUID,
    /** What the job does: its handler's name, the same for every job of the kind. */
    val kind: String,
    /** The closed failure code, or the exception's class name. */
    val failure: String,
    val failedAt: Instant,
    /** How many times it ran and failed. */
    val failures: Int,
)

/** One page of failed jobs, the latest failure first. */
data class FailedJobPage(
    val items: List<FailedJob>,
    val totalItems: Long,
)

/** What running every failed job of a kind again did. */
data class FailedJobsRerun(
    val requeued: Int,
    /** Whether the limit was reached, so that more may be left. */
    val more: Boolean,
)

/**
 * Finds the jobs that need a person and runs them again (ADR 0063, decision 13). A job runs again
 * under its own id and its handler checks the current state first, so work already done since is
 * not repeated.
 */
@Component
class FailedJobs(
    private val storage: StorageProvider,
    private val requeuer: FailedJobRequeuer,
) {
    /** One page of the failed jobs. */
    fun page(
        page: Int,
        size: Int,
    ): FailedJobPage {
        val found =
            storage.getJobs(
                StateName.FAILED,
                OffsetBasedPage.descOnUpdatedAt(page.toLong() * size, size),
            )
        return FailedJobPage(found.items.map { it.toFailedJob() }, found.total)
    }

    /** Runs one job again if it is failed. */
    fun rerun(jobId: UUID): JobRequeueOutcome = requeuer.requeueIfFailed(jobId)

    /**
     * Runs at most [limit] failed jobs of [kind] again, the latest failure first.
     *
     * The list is read from its end to its start. Jobs leave it meanwhile, here or through another
     * operator, and that only moves the ones not read yet towards the start, where the scan still
     * comes; read the other way, they would move behind it and be missed.
     */
    fun rerunAll(
        kind: String,
        limit: Int,
    ): FailedJobsRerun {
        var requeued = 0
        var unread = failedByAge(offset = 0, size = 1).total
        while (unread > 0) {
            val offset = maxOf(unread - BATCH, 0)
            val batch = failedByAge(offset, (unread - offset).toInt()).items
            for (job in batch.asReversed().filter { it.kind == kind }) {
                if (requeued == limit) return FailedJobsRerun(requeued, more = true)
                if (rerun(job.id) == JobRequeueOutcome.REQUEUED) requeued++
            }
            unread = offset
        }
        return FailedJobsRerun(requeued, more = false)
    }

    private fun failedByAge(
        offset: Long,
        size: Int,
    ): Page<Job> = storage.getJobs(StateName.FAILED, OffsetBasedPage.ascOnUpdatedAt(offset, size))

    private val Job.kind: String
        get() =
            jobDetails.className
                .substringAfterLast('.')
                .removeSuffix("JobRequestHandler")

    private fun Job.toFailedJob(): FailedJob {
        val last = jobStates.last { it is FailedState } as FailedState
        return FailedJob(
            id = id,
            kind = kind,
            failure = last.safeFailure(),
            failedAt = last.createdAt,
            failures = jobStates.count { it is FailedState },
        )
    }

    /** Only a [JobFailureException] is known to have a message that is safe to show. */
    private fun FailedState.safeFailure(): String {
        val safe =
            runCatching {
                JobFailureException::class.java.isAssignableFrom(Class.forName(exceptionType))
            }.getOrDefault(false)
        return exceptionMessage?.takeIf { safe } ?: exceptionType.substringAfterLast('.')
    }

    private companion object {
        const val BATCH = 100
    }
}
