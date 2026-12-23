package com.finaxis.platform.common.jobs

import com.finaxis.platform.SharedTestContainers
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.awaitility.Awaitility.await
import org.jobrunr.jobs.lambdas.JobRequest
import org.jobrunr.jobs.lambdas.JobRequestHandler
import org.jobrunr.jobs.mappers.JobMapper
import org.jobrunr.scheduling.JobRequestScheduler
import org.jobrunr.server.BackgroundJobServer
import org.jobrunr.server.BackgroundJobServerConfiguration.usingStandardBackgroundJobServerConfiguration
import org.jobrunr.spring.autoconfigure.JobRunrProperties
import org.jobrunr.storage.StorageProvider
import org.jobrunr.storage.sql.common.SqlStorageProviderFactory
import org.jobrunr.utils.mapper.jackson3.Jackson3JsonMapper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.ObjectProvider
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/**
 * A real JobRunr worker through a real loss of its database (ADR 0063, decision 14). The database
 * refuses connections and drops the ones it has, which is what the worker sees of an outage; the
 * shared server itself stays up for the other tests.
 *
 * The middle assertion is the reason the supervisor exists. If it ever fails, JobRunr has learned
 * to recover by itself and the supervisor can go.
 */
class JobRunrWorkerOutageIntegrationTests {
    private val mapper = Jackson3JsonMapper()
    private val storage = storageOnADatabaseOfItsOwn()
    private val worker =
        BackgroundJobServer(
            storage,
            mapper,
            null,
            usingStandardBackgroundJobServerConfiguration()
                .andPollIntervalInSeconds(POLL_SECONDS)
                .andWorkerCount(1),
        )
    private val supervisor =
        JobRunrWorkerSupervisor(
            mock<ObjectProvider<BackgroundJobServer>>().also {
                whenever(it.ifAvailable).thenReturn(worker)
            },
            storage,
            JobWorkerSupervisorProperties(),
            JobRunrProperties().apply { backgroundJobServer.isEnabled = true },
            mock(),
            SimpleMeterRegistry(),
        )

    @AfterEach
    fun stopEverything() {
        SharedTestContainers.executeAsSuperuser("ALTER DATABASE $DATABASE ALLOW_CONNECTIONS true")
        worker.stop()
        storage.close()
        SharedTestContainers.executeAsSuperuser("DROP DATABASE $DATABASE WITH (FORCE)")
    }

    @Test
    fun `a worker that a database outage stopped runs queued work again`() {
        val jobs = JobRequestScheduler(storage, emptyList())
        worker.start()
        supervisor.onApplicationReady()
        jobs.enqueue(CountedJob())
        patiently().until { runs.get() == 1 }

        SharedTestContainers.executeAsSuperuser(
            "ALTER DATABASE $DATABASE ALLOW_CONNECTIONS false",
            "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '$DATABASE'",
        )
        patiently().until { !worker.isRunning }
        supervisor.check()
        check(!worker.isRunning) { "started a worker whose database still refuses it" }

        SharedTestContainers.executeAsSuperuser("ALTER DATABASE $DATABASE ALLOW_CONNECTIONS true")
        jobs.enqueue(CountedJob())
        patiently()
            .during(Duration.ofSeconds(2L * POLL_SECONDS))
            .until { !worker.isRunning && runs.get() == 1 }

        supervisor.check()

        patiently().until { runs.get() == 2 }
    }

    /** JobRunr's own threads die of the outage, which Awaitility would otherwise rethrow here. */
    private fun patiently() = await().dontCatchUncaughtExceptions().atMost(PATIENCE)

    private fun storageOnADatabaseOfItsOwn(): StorageProvider {
        runs.set(0)
        SharedTestContainers.executeAsSuperuser("CREATE DATABASE $DATABASE")
        val (user, password) = SharedTestContainers.superuser
        return SqlStorageProviderFactory
            .using(DriverManagerDataSource(SharedTestContainers.jdbcUrl(DATABASE), user, password))
            .also { it.setJobMapper(JobMapper(mapper)) }
    }

    /** A job that only counts its runs. */
    class CountedJob : JobRequest {
        override fun getJobRequestHandler() = CountedJobHandler::class.java
    }

    /** JobRunr creates it by reflection, so the count is shared. */
    class CountedJobHandler : JobRequestHandler<CountedJob> {
        override fun run(jobRequest: CountedJob) {
            runs.incrementAndGet()
        }
    }

    private companion object {
        const val DATABASE = "job_worker_outage"
        const val POLL_SECONDS = 5
        val PATIENCE: Duration = Duration.ofSeconds(60)
        val runs = AtomicInteger()
    }
}
