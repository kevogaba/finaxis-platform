package com.finaxis.platform.common.jobs

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.awaitility.Awaitility.await
import org.jobrunr.server.BackgroundJobServer
import org.jobrunr.spring.autoconfigure.JobRunrProperties
import org.jobrunr.storage.StorageException
import org.jobrunr.storage.StorageProvider
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.atLeast
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.reset
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.availability.AvailabilityChangeEvent
import org.springframework.boot.availability.LivenessState
import org.springframework.context.ApplicationContext
import org.springframework.context.ApplicationEvent
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JobRunrWorkerSupervisorTests {
    private val registry = SimpleMeterRegistry()
    private val worker = mock<BackgroundJobServer>()
    private val storage = mock<StorageProvider>()
    private val liveness = mutableListOf<Any>()
    private val context =
        mock<ApplicationContext> {
            on { publishEvent(any<ApplicationEvent>()) } doAnswer { call ->
                liveness += (call.arguments.single() as AvailabilityChangeEvent<*>).state
            }
        }
    private val supervisor = supervisor()

    @Test
    fun `a stopped worker is started again and counted`() {
        supervisor.onApplicationReady()
        whenever(worker.isRunning).thenReturn(false, true)

        supervisor.check()

        verify(worker).start()
        assertEquals(1.0, restarts())
    }

    @Test
    fun `a running worker is left alone`() {
        supervisor.onApplicationReady()
        whenever(worker.isRunning).thenReturn(true)

        supervisor.check()

        verify(worker, never()).start()
    }

    @Test
    fun `the first start is left to JobRunr`() {
        supervisor.check()

        verify(worker, never()).start()
    }

    @Test
    fun `a worker is not started while the storage does not answer`() {
        supervisor.onApplicationReady()
        whenever(storage.backgroundJobServers).doThrow(StorageException("down"))

        supervisor.check()

        verify(worker, never()).start()
        assertEquals(0.0, restarts())
    }

    @Test
    fun `a worker that stays paused is not counted as restarted`() {
        supervisor.onApplicationReady()

        supervisor.check()

        assertEquals(0.0, restarts())
    }

    @Test
    fun `an instance without a worker has nothing to supervise`() {
        val none = supervisor(server = null, registry = SimpleMeterRegistry())
        none.onApplicationReady()

        none.check()

        verify(storage, never()).backgroundJobServers
    }

    @Test
    fun `a worker that is switched off is never started, though the image holds its bean`() {
        val off = supervisor(enabled = false, registry = SimpleMeterRegistry())
        off.onApplicationReady()

        off.check()

        verify(worker, never()).start()
    }

    @Test
    fun `a worker that will not start makes the instance broken until it does`() {
        supervisor.onApplicationReady()
        whenever(worker.start()).doThrow(IllegalStateException("stuck"))

        repeat(2) { supervisor.check() }
        assertEquals(emptyList(), liveness)
        repeat(2) { supervisor.check() }
        assertEquals(listOf<Any>(LivenessState.BROKEN), liveness)

        reset(worker)
        whenever(worker.isRunning).thenReturn(false, true)
        supervisor.check()
        assertEquals(listOf<Any>(LivenessState.BROKEN, LivenessState.CORRECT), liveness)
    }

    @Test
    fun `an unreachable storage never makes the instance broken`() {
        supervisor.onApplicationReady()
        whenever(storage.backgroundJobServers).doThrow(StorageException("down"))

        repeat(10) { supervisor.check() }

        assertEquals(emptyList(), liveness)
    }

    @Test
    fun `a failed check does not end the checks, and stopping does`() {
        val quick = supervisor(interval = Duration.ofSeconds(1), registry = SimpleMeterRegistry())
        quick.onApplicationReady()
        whenever(storage.backgroundJobServers).doThrow(StorageException("down"))

        quick.start()
        quick.start()
        assertTrue(quick.isRunning)
        await().atMost(Duration.ofSeconds(10)).untilAsserted {
            verify(storage, atLeast(2)).backgroundJobServers
        }
        quick.stop()
        quick.stop()

        assertFalse(quick.isRunning)
    }

    @Test
    fun `an interval below one second is refused`() {
        assertThrows<IllegalArgumentException> {
            JobWorkerSupervisorProperties(Duration.ofMillis(999))
        }
        assertEquals(Duration.ofSeconds(10), JobWorkerSupervisorProperties().checkInterval)
    }

    private fun restarts() = registry.get("finaxis.jobs.worker.restarts").counter().count()

    private fun supervisor(
        server: BackgroundJobServer? = worker,
        interval: Duration = Duration.ofSeconds(30),
        enabled: Boolean = true,
        registry: SimpleMeterRegistry = this.registry,
    ): JobRunrWorkerSupervisor {
        val provider = mock<ObjectProvider<BackgroundJobServer>>()
        whenever(provider.ifAvailable).thenReturn(server)
        return JobRunrWorkerSupervisor(
            provider,
            storage,
            JobWorkerSupervisorProperties(interval),
            JobRunrProperties().apply { backgroundJobServer.isEnabled = enabled },
            context,
            registry,
        )
    }
}
