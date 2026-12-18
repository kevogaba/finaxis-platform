package com.finaxis.platform.regulatory.application.resolution

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.time.Clock
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Whether a resolution asked for a tenant's pack or a named pack (`entry` tag). */
enum class PolicyEntry {
    /** A tenant's bound pack, resolved on a date (`forTenant`). */
    TENANT,

    /** A pack named by its code (`forPack`). */
    PACK,
}

/** The outcome of one resolution (`outcome` tag). */
enum class ResolutionOutcome {
    /** A snapshot was returned. */
    RESOLVED,

    /** No binding of the tenant is in force on the date. */
    BINDING_MISSING,

    /** No pack has the code. */
    PACK_NOT_FOUND,

    /** The pack has no approved version whose window holds the date. */
    PACK_VERSION_MISSING,

    /** The version's content failed its check. */
    CONTENT_MISMATCH,
}

/** Where a content check ran (`source` tag). */
enum class ContentCheckSource {
    /** The first load of a version into this process. */
    LOAD,

    /** The daily sweep. */
    SWEEP,
}

/** The outcome of one content check (`outcome` tag). */
enum class ContentCheckOutcome {
    /** The content matches its approval. */
    VERIFIED,

    /** The content does not match its approval. */
    MISMATCH,

    /**
     * The check itself failed to run: a sweep's check threw, or a load's verified revision failed
     * to decode (the loader counts that one; the sweep does not decode).
     */
    ERROR,
}

/**
 * The policy's meters and its one structured log line (#510, decision L). Every tag is a closed
 * enum, lower-cased; no organisation, pack, version id or code is a tag, and a mismatch logs the
 * version id and the reason, never a digest, citation or value. Only this class in `regulatory`
 * touches Micrometer (`RegulatoryPolicyBoundaryRuleTests`).
 */
@Component
class RegulatoryPolicyTelemetry(
    private val registry: MeterRegistry,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(RegulatoryPolicyTelemetry::class.java)

    /** The last sweep's mismatch count, held here because the registry keeps a gauge weakly. */
    private val mismatched = AtomicInteger()

    /** The last sweep's time, held here for the same reason. */
    private val lastRunEpochSeconds = AtomicLong()

    /** Whether the two sweep gauges are registered; the first sweep registers them. */
    private val gaugesRegistered = AtomicBoolean(false)

    /** Counts one resolution by its [entry] and [outcome]. */
    fun resolution(
        entry: PolicyEntry,
        outcome: ResolutionOutcome,
    ) {
        Counter
            .builder(RESOLUTIONS)
            .baseUnit(RESOLUTION_UNIT)
            .tags(
                "entry",
                entry.name.lowercase(),
                "outcome",
                outcome.name.lowercase(),
            ).register(registry)
            .increment()
    }

    /** Counts one content check by its [source], [outcome] and [reason] (`none` when null). */
    fun contentCheck(
        source: ContentCheckSource,
        outcome: ContentCheckOutcome,
        reason: ContentMismatchReason?,
    ) {
        Counter
            .builder(CHECKS)
            .baseUnit(CHECK_UNIT)
            .tags(
                "source",
                source.name.lowercase(),
                "outcome",
                outcome.name.lowercase(),
                "reason",
                reason?.name?.lowercase() ?: NO_REASON,
            ).register(registry)
            .increment()
    }

    /**
     * Records one mismatch: the `ERROR` log line of decision L (the version id and the reason,
     * never the content), then a mismatch count of [source].
     */
    fun mismatchDetected(
        versionId: UUID,
        reason: ContentMismatchReason,
        source: ContentCheckSource,
    ) {
        log.error(
            "regulatory pack version content mismatch versionId={} reason={} source={}",
            versionId,
            reason,
            source,
        )
        contentCheck(source, ContentCheckOutcome.MISMATCH, reason)
    }

    /**
     * Publishes a finished sweep: [mismatchedVersions] found, and the time now. The values are set
     * before the gauges are registered, so the first export never reads a placeholder zero.
     */
    fun sweepCompleted(mismatchedVersions: Int) {
        mismatched.set(mismatchedVersions)
        lastRunEpochSeconds.set(clock.instant().epochSecond)
        if (gaugesRegistered.compareAndSet(false, true)) {
            Gauge
                .builder(MISMATCHED_VERSIONS, mismatched) { it.get().toDouble() }
                .baseUnit(VERSION_UNIT)
                .register(registry)
            Gauge
                .builder(LAST_RUN_EPOCH_SECONDS, lastRunEpochSeconds) { it.get().toDouble() }
                .baseUnit(SECOND_UNIT)
                .register(registry)
        }
    }

    private companion object {
        const val RESOLUTIONS = "finaxis.regulatory.policy.resolutions"
        const val CHECKS = "finaxis.regulatory.content_check.checks"
        const val MISMATCHED_VERSIONS = "finaxis.regulatory.content_check.mismatched_versions"
        const val LAST_RUN_EPOCH_SECONDS = "finaxis.regulatory.content_check.last_run_epoch_seconds"
        const val NO_REASON = "none"

        /** UCUM units, as ADR 0052 and the accounting and business-date meters write them. */
        const val RESOLUTION_UNIT = "{resolution}"
        const val CHECK_UNIT = "{check}"
        const val VERSION_UNIT = "{version}"
        const val SECOND_UNIT = "s"
    }
}
