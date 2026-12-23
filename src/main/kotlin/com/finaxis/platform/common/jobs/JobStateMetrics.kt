package com.finaxis.platform.common.jobs

import io.micrometer.core.instrument.MeterRegistry
import jakarta.annotation.PreDestroy
import org.jobrunr.spring.autoconfigure.JobRunrProperties
import org.jobrunr.storage.StorageProvider
import org.jobrunr.storage.metrics.StorageProviderMetricsBinder
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component

/**
 * Publishes JobRunr's `jobrunr.jobs.by-state` where `jobrunr.jobs.metrics.enabled` is true when the
 * container starts. The starter's own binder hangs on a bean condition Spring AOT freezes at image
 * build, where the property is false, so this creates the same binder unless the starter did.
 */
@Component
class JobStateMetrics(
    private val properties: JobRunrProperties,
    private val storage: StorageProvider,
    private val registry: MeterRegistry,
    private val fromStarter: ObjectProvider<StorageProviderMetricsBinder>,
) {
    private var binder: StorageProviderMetricsBinder? = null

    /** Binds once the application is up, when JobRunr's tables exist. */
    @EventListener(ApplicationReadyEvent::class)
    fun bind() {
        if (!properties.jobs.metrics.isEnabled || fromStarter.ifAvailable != null) return
        binder = StorageProviderMetricsBinder(storage, registry)
    }

    /** Stops the periodic count. */
    @PreDestroy
    fun close() {
        binder?.close()
    }
}
