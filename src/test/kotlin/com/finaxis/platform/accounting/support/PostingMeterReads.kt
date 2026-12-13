package com.finaxis.platform.accounting.support

import io.micrometer.core.instrument.MeterRegistry

/**
 * Reads of the posting meters from the real registry (ADR 0052), for integration tests that
 * assert deltas: the registry is shared by the whole test context, so a scenario reads each
 * counter before and after itself. An unregistered counter reads as zero.
 */
internal object PostingMeterReads {
    /** The attempt counter of [entryType] and [outcome]. */
    fun attempts(
        registry: MeterRegistry,
        entryType: String,
        outcome: String,
    ): Double = counter(registry, ATTEMPTS, "entry_type", entryType, "outcome", outcome)

    /** The rejection counter of [entryType] and [reason]. */
    fun rejections(
        registry: MeterRegistry,
        entryType: String,
        reason: String,
    ): Double = counter(registry, REJECTIONS, "entry_type", entryType, "reason", reason)

    /** The integrity-violation counter of [check] (ADR 0052, decision 9). */
    fun integrityViolations(
        registry: MeterRegistry,
        check: String,
    ): Double = counter(registry, VIOLATIONS, "check", check)

    private fun counter(
        registry: MeterRegistry,
        name: String,
        vararg tags: String,
    ): Double =
        registry
            .find(name)
            .tags(*tags)
            .counter()
            ?.count() ?: 0.0

    private const val ATTEMPTS = "finaxis.accounting.posting.attempts"
    private const val REJECTIONS = "finaxis.accounting.posting.rejections"
    private const val VIOLATIONS = "finaxis.accounting.integrity.violations"
}
