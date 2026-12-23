package com.finaxis.platform.common.jobs

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.jobrunr.spring.autoconfigure.JobRunrProperties
import org.jobrunr.storage.JobStats
import org.jobrunr.storage.StorageProvider
import org.jobrunr.storage.metrics.StorageProviderMetricsBinder
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.ObjectProvider
import kotlin.test.assertEquals

class JobStateMetricsTests {
    private val registry = SimpleMeterRegistry()
    private val storage =
        mock<StorageProvider>().also { whenever(it.jobStats).thenReturn(JobStats.empty()) }

    @Test
    fun `job counts are published where they are switched on, until the shutdown`() {
        val metrics = metrics(enabled = true)

        metrics.bind()
        assertEquals(9, registry.find("jobrunr.jobs.by-state").gauges().size)
        metrics.close()

        verify(storage).removeJobStorageOnChangeListener(any())
    }

    @Test
    fun `jobs are not counted where that is switched off`() {
        metrics(enabled = false).run {
            bind()
            close()
        }

        verify(storage, never()).jobStats
    }

    @Test
    fun `the starter's own binder is not doubled`() {
        metrics(enabled = true, fromStarter = mock()).bind()

        verify(storage, never()).jobStats
    }

    private fun metrics(
        enabled: Boolean,
        fromStarter: StorageProviderMetricsBinder? = null,
    ) = JobStateMetrics(
        JobRunrProperties().apply { jobs.metrics.isEnabled = enabled },
        storage,
        registry,
        mock<ObjectProvider<StorageProviderMetricsBinder>>().also {
            whenever(it.ifAvailable).thenReturn(fromStarter)
        },
    )
}
