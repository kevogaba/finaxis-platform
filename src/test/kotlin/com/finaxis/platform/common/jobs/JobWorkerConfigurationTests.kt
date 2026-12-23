package com.finaxis.platform.common.jobs

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.jobrunr.dashboard.JobRunrDashboardWebServer
import org.jobrunr.server.BackgroundJobServer
import org.jobrunr.spring.autoconfigure.JobRunrProperties
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.ObjectProvider
import kotlin.test.assertEquals

/** What a container image does, where the worker bean exists whatever the switch says. */
class JobWorkerConfigurationTests {
    private val configuration = JobWorkerConfiguration()
    private val worker = mock<BackgroundJobServer>()
    private val dashboard = mock<JobRunrDashboardWebServer>()

    @Test
    fun `a worker switched on is started and stopped with the application`() {
        starter(enabled = true).run {
            startup()
            destroy()
        }

        verify(worker).start()
        verify(worker).stop()
    }

    @Test
    fun `a worker switched off is never started, whatever the dashboard does`() {
        starter(enabled = false, dashboardEnabled = true).startup()

        verify(worker, never()).start()
        verify(dashboard).start()
    }

    @Test
    fun `a dashboard switched off is never started`() {
        starter(enabled = true, dashboardEnabled = false).startup()

        verify(worker).start()
        verify(dashboard, never()).start()
    }

    @Test
    fun `where a login is required, a dashboard without a complete one refuses the start`() {
        listOf(null to null, "ops" to "", "" to "secret").forEach { (username, password) ->
            assertThrows<IllegalStateException> {
                starter(true, true, loginRequired = true, username, password)
            }
        }
        starter(true, true, loginRequired = true, "ops", "secret").startup()
        verify(dashboard).start()

        starter(true, false, loginRequired = true)
    }

    @Test
    fun `only an instance that runs a worker publishes JobRunr's server metrics`() {
        assertEquals(listOf(HEARTBEAT, "other"), published(enabled = true))
        assertEquals(listOf("other"), published(enabled = false))
        assertEquals(listOf("other"), published(enabled = true, metrics = false))
    }

    private fun starter(
        enabled: Boolean,
        dashboardEnabled: Boolean = false,
        loginRequired: Boolean = false,
        username: String? = null,
        password: String? = null,
    ) = configuration.jobRunrStarter(
        provider(worker),
        provider(dashboard),
        properties(enabled).apply {
            dashboard.isEnabled = dashboardEnabled
            dashboard.username = username
            dashboard.password = password
        },
        JobDashboardProperties(loginRequired),
        JobRetryProperties(),
    )

    private fun published(
        enabled: Boolean,
        metrics: Boolean = true,
    ): List<String> {
        val registry = SimpleMeterRegistry()
        val properties =
            properties(enabled).apply { backgroundJobServer.metrics.isEnabled = metrics }
        registry.config().meterFilter(configuration.jobWorkerMeterFilter(properties))
        listOf(HEARTBEAT, "other").forEach { registry.counter(it) }
        return registry.meters.map { it.id.name }.sorted()
    }

    private fun properties(enabled: Boolean) =
        JobRunrProperties().apply { backgroundJobServer.isEnabled = enabled }

    private inline fun <reified T : Any> provider(bean: T): ObjectProvider<T> =
        mock<ObjectProvider<T>>().also { whenever(it.ifAvailable).thenReturn(bean) }

    private companion object {
        const val HEARTBEAT = "jobrunr.background-job-server.last-heartbeat"
    }
}
