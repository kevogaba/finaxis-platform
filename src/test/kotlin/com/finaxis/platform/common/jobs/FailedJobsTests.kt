package com.finaxis.platform.common.jobs

import com.finaxis.platform.common.id.uuidV7
import org.jobrunr.jobs.Job
import org.jobrunr.jobs.lambdas.JobRequest
import org.jobrunr.jobs.lambdas.JobRequestHandler
import org.jobrunr.jobs.mappers.JobMapper
import org.jobrunr.jobs.states.StateName
import org.jobrunr.scheduling.JobRequestScheduler
import org.jobrunr.storage.InMemoryStorageProvider
import org.jobrunr.storage.Page
import org.jobrunr.storage.navigation.PageRequest
import org.jobrunr.utils.mapper.jackson.JacksonJsonMapper
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals

/** [FailedJobs] against JobRunr's in-memory storage, so every state is a real one. */
class FailedJobsTests {
    private val storage =
        InterruptedStorageProvider().apply { setJobMapper(JobMapper(JacksonJsonMapper())) }
    private val scheduler = JobRequestScheduler(storage)
    private val failedJobs = FailedJobs(storage, JobRunrFailedJobRequeuer(storage))

    @Test
    fun `a failure shows its code when that is safe and only its class when it may not be`() {
        val coded = enqueue(FirstJobRequest)
        fail(coded, JobFailureException("IDENTITY_PROVIDER_FAILED", IllegalStateException()))
        val raw = enqueue(SecondJobRequest)
        fail(raw, IllegalStateException("someone@example.test already exists"))
        enqueue(FirstJobRequest)

        val page = failedJobs.page(page = 0, size = 10)

        assertEquals(2, page.totalItems)
        assertEquals(
            mapOf(
                coded to ("First" to "IDENTITY_PROVIDER_FAILED"),
                raw to ("Second" to "IllegalStateException"),
            ),
            page.items.associate { it.id to (it.kind to it.failure) },
        )
        assertEquals(listOf(1, 1), page.items.map { it.failures })
    }

    @Test
    fun `pages do not overlap`() {
        repeat(5) { fail(enqueue(FirstJobRequest)) }

        val ids = (0..2).flatMap { page -> failedJobs.page(page, 2).items.map { it.id } }

        assertEquals(5, ids.toSet().size)
        assertEquals(5, ids.size)
    }

    @Test
    fun `only the failed jobs of the kind run again`() {
        val first = List(3) { enqueue(FirstJobRequest) }.onEach { fail(it) }
        val second = enqueue(SecondJobRequest).also { fail(it) }

        assertEquals(FailedJobsRerun(3, more = false), failedJobs.rerunAll("First", limit = 10))

        assertEquals(setOf(StateName.ENQUEUED), first.map { state(it) }.toSet())
        assertEquals(StateName.FAILED, state(second))
    }

    @Test
    fun `more than one batch of another kind does not hide the wanted one`() {
        repeat(120) { fail(enqueue(SecondJobRequest)) }
        val wanted = enqueue(FirstJobRequest).also { fail(it) }

        assertEquals(1, failedJobs.rerunAll("First", limit = 10).requeued)
        assertEquals(StateName.ENQUEUED, state(wanted))
    }

    @Test
    fun `a job is not passed over when others leave the failed ones during the scan`() {
        val oldest = List(100) { enqueue(SecondJobRequest) }.onEach { fail(it) }
        val wanted = enqueue(FirstJobRequest).also { fail(it) }
        repeat(100) { fail(enqueue(SecondJobRequest)) }
        // Another operator re-runs the oldest jobs right after this call read its first batch.
        val requeuer = JobRunrFailedJobRequeuer(storage)
        storage.afterFirstBatch = { oldest.forEach(requeuer::requeueIfFailed) }

        assertEquals(FailedJobsRerun(1, more = false), failedJobs.rerunAll("First", limit = 10))
        assertEquals(StateName.ENQUEUED, state(wanted))
    }

    @Test
    fun `the limit stops a call and says that more is left`() {
        repeat(3) { fail(enqueue(FirstJobRequest)) }

        assertEquals(FailedJobsRerun(2, more = true), failedJobs.rerunAll("First", limit = 2))
        assertEquals(FailedJobsRerun(1, more = false), failedJobs.rerunAll("First", limit = 2))
    }

    private fun enqueue(request: JobRequest): UUID =
        uuidV7().also { scheduler.enqueue(it, request) }

    private fun fail(
        jobId: UUID,
        failure: Exception = IllegalStateException("probe"),
    ) {
        val job = storage.getJobById(jobId)
        job.failed("probe failure", failure)
        storage.save(job)
    }

    private fun state(jobId: UUID) = storage.getJobById(jobId).state

    /** Runs [afterFirstBatch] once, after the first full batch of jobs is read. */
    private class InterruptedStorageProvider : InMemoryStorageProvider() {
        var afterFirstBatch: (() -> Unit)? = null

        override fun getJobs(
            state: StateName,
            pageRequest: PageRequest,
        ): Page<Job> {
            val page = super.getJobs(state, pageRequest)
            if (page.items.size > 1) afterFirstBatch.also { afterFirstBatch = null }?.invoke()
            return page
        }
    }

    private object FirstJobRequest : JobRequest {
        override fun getJobRequestHandler() = FirstJobRequestHandler::class.java
    }

    private object SecondJobRequest : JobRequest {
        override fun getJobRequestHandler() = SecondJobRequestHandler::class.java
    }
}

internal class FirstJobRequestHandler : JobRequestHandler<JobRequest> {
    override fun run(jobRequest: JobRequest) = Unit
}

internal class SecondJobRequestHandler : JobRequestHandler<JobRequest> {
    override fun run(jobRequest: JobRequest) = Unit
}
