package com.finaxis.platform.regulatory.application.resolution

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.finaxis.platform.common.id.uuidV7
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The policy's meters and its one structured log line (#510, decision L). A mismatch names the
 * version and the reason, never a digest, citation or value.
 */
class RegulatoryPolicyTelemetryTests {
    private val registry = SimpleMeterRegistry()
    private val instant = Instant.parse("2049-03-04T05:06:07Z")
    private val clock = Clock.fixed(instant, ZoneOffset.UTC)
    private val telemetry = RegulatoryPolicyTelemetry(registry, clock)

    @Test
    fun `a resolution counts by entry and outcome`() {
        telemetry.resolution(PolicyEntry.TENANT, ResolutionOutcome.BINDING_MISSING)

        assertEquals(
            1.0,
            registry
                .get(RESOLUTIONS)
                .tags("entry", "tenant", "outcome", "binding_missing")
                .counter()
                .count(),
        )
    }

    @Test
    fun `a verified check with no reason is tagged none`() {
        telemetry.contentCheck(ContentCheckSource.SWEEP, ContentCheckOutcome.VERIFIED, null)

        assertEquals(
            1.0,
            registry
                .get(CHECKS)
                .tags("source", "sweep", "outcome", "verified", "reason", "none")
                .counter()
                .count(),
        )
    }

    @Test
    fun `a mismatch counts by source, outcome and reason and logs no digest`() {
        val versionId = uuidV7()
        val logger = LoggerFactory.getLogger(RegulatoryPolicyTelemetry::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(appender)
        try {
            telemetry.mismatchDetected(
                versionId,
                ContentMismatchReason.APPROVAL_DIGEST,
                ContentCheckSource.LOAD,
            )
        } finally {
            logger.detachAppender(appender)
        }

        val errors = appender.list.filter { it.level == Level.ERROR }
        assertEquals(1, errors.size)
        val message = errors.single().formattedMessage
        assertTrue(message.contains(versionId.toString()), message)
        assertTrue(message.contains("APPROVAL_DIGEST"), message)
        assertFalse(HEX_DIGEST.containsMatchIn(message), message)
        assertEquals(
            1.0,
            registry
                .get(CHECKS)
                .tags("source", "load", "outcome", "mismatch", "reason", "approval_digest")
                .counter()
                .count(),
        )
    }

    @Test
    fun `the sweep gauges hold the last run`() {
        telemetry.sweepCompleted(3)
        telemetry.sweepCompleted(0)

        assertEquals(0.0, registry.get(MISMATCHED).gauge().value())
        assertEquals(
            instant.epochSecond.toDouble(),
            registry.get(LAST_RUN).gauge().value(),
        )
    }

    @Test
    fun `the mismatched gauge reads the first sweep's count after registration`() {
        telemetry.sweepCompleted(3)

        assertEquals(3.0, registry.get(MISMATCHED).gauge().value())
    }

    @Test
    fun `the meters carry their UCUM units`() {
        telemetry.resolution(PolicyEntry.PACK, ResolutionOutcome.RESOLVED)
        telemetry.contentCheck(ContentCheckSource.SWEEP, ContentCheckOutcome.VERIFIED, null)
        telemetry.sweepCompleted(0)

        assertEquals(
            RESOLUTION_UNIT,
            registry
                .get(RESOLUTIONS)
                .counter()
                .id.baseUnit,
        )
        assertEquals(
            CHECK_UNIT,
            registry
                .get(CHECKS)
                .counter()
                .id.baseUnit,
        )
        assertEquals(
            VERSION_UNIT,
            registry
                .get(MISMATCHED)
                .gauge()
                .id.baseUnit,
        )
        assertEquals(
            SECONDS_UNIT,
            registry
                .get(LAST_RUN)
                .gauge()
                .id.baseUnit,
        )
    }

    private companion object {
        const val RESOLUTIONS = "finaxis.regulatory.policy.resolutions"
        const val CHECKS = "finaxis.regulatory.content_check.checks"
        const val MISMATCHED = "finaxis.regulatory.content_check.mismatched_versions"
        const val LAST_RUN = "finaxis.regulatory.content_check.last_run_epoch_seconds"
        const val RESOLUTION_UNIT = "{resolution}"
        const val CHECK_UNIT = "{check}"
        const val VERSION_UNIT = "{version}"
        const val SECONDS_UNIT = "s"
        val HEX_DIGEST = Regex("[0-9a-f]{64}")
    }
}
