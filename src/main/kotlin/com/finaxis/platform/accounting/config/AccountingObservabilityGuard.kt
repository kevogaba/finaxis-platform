package com.finaxis.platform.accounting.config

import io.micrometer.core.instrument.Meter
import io.micrometer.core.instrument.config.MeterFilter
import io.micrometer.core.instrument.config.MeterFilterReply
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

/**
 * The runtime layer of the accounting sensitive-data rule (ADR 0052, decision 2): a [MeterFilter]
 * over the accounting meters and the business-date meters that refuses any meter carrying a tag
 * key outside [ALLOWED_TAG_KEYS], and caps the distinct values each allowed key may take at
 * [MAX_DISTINCT_VALUES_PER_KEY]. The cap's check-then-add is not atomic, so concurrent first-time
 * values can overshoot that bound by a few; the overshoot is bounded and accepted.
 *
 * The property looked for was none: Spring Boot has no property that restricts the tag keys of a
 * meter. The closest are `management.metrics.enable.*`, which switches whole meters on and off by
 * name, and `management.metrics.tags.*`, which adds common tags to every meter; neither can say
 * "only these keys, and no others", so a deny-by-key rule is a [MeterFilter] bean. The caps use
 * Micrometer's own `MeterFilter.maximumAllowableTags`, the documented last-resort bound, once per
 * allowed key and guarded prefix.
 *
 * A refused meter is logged once per meter name with the offending key, never its value. Every
 * other meter gets `NEUTRAL`, so the filter has no effect on the rest of the application. Spring
 * Boot applies every [MeterFilter] bean to the registry, so this is registered as a bean in
 * [AccountingModuleConfiguration]; no property of the library can register it instead. It lives in
 * `config` because it is infrastructure wiring, and it is the one accounting file that imports
 * `io.micrometer` outside `application.observability`, as `AccountingTelemetryRuleTests` records.
 */
class AccountingObservabilityGuard : MeterFilter {
    private val logger = LoggerFactory.getLogger(AccountingObservabilityGuard::class.java)
    private val warnedMeterNames: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val distinctValueCaps: List<MeterFilter> =
        GUARDED_PREFIXES.flatMap { prefix ->
            ALLOWED_TAG_KEYS.map { key ->
                MeterFilter.maximumAllowableTags(
                    prefix,
                    key,
                    MAX_DISTINCT_VALUES_PER_KEY,
                    MeterFilter.deny(),
                )
            }
        }

    /**
     * Denies a guarded meter whose tag keys include one outside [ALLOWED_TAG_KEYS]; otherwise
     * asks each per-key cap whether it accepts the meter, and denies it if any cap is full.
     */
    override fun accept(id: Meter.Id): MeterFilterReply {
        if (GUARDED_PREFIXES.none { id.name.startsWith(it) }) {
            return MeterFilterReply.NEUTRAL
        }
        val disallowed = id.tags.firstOrNull { it.key !in ALLOWED_TAG_KEYS }
        if (disallowed != null) {
            warnOnce(id.name, disallowed.key)
            return MeterFilterReply.DENY
        }
        val capped = distinctValueCaps.any { it.accept(id) == MeterFilterReply.DENY }
        return if (capped) MeterFilterReply.DENY else MeterFilterReply.NEUTRAL
    }

    /** One WARN per meter name, naming the meter and the offending key, never a value. */
    private fun warnOnce(
        meterName: String,
        key: String,
    ) {
        if (warnedMeterNames.add(meterName)) {
            logger
                .atWarn()
                .addKeyValue("meter", meterName)
                .addKeyValue("tag_key", key)
                .log("accounting meter refused: tag key is not allow-listed")
        }
    }

    /** The tag keys and caps that [AccountingObservabilityGuard] enforces. */
    companion object {
        /**
         * The only tag keys a guarded meter may carry (ADR 0052, decision 2). The first nine are
         * written by accounting code, and every value of them is a constant of a closed enum. The
         * last two are framework-added, not written by accounting code:
         *
         * - `error` is added by Micrometer's observation handler to every observation timer. Its
         *   value is a stand-in's class name, `StageFailure`, or `none`, never a message: the real
         *   exception is never passed to an observation (`AccountingTelemetry.stage`).
         * - `module.identifier` is added by Spring Modulith's observation context to observations
         *   made inside a module. Its value is the name of an application module from the closed
         *   set of modules, never an identifier of a business object.
         *
         * Both are bounded by [MAX_DISTINCT_VALUES_PER_KEY] like every other key. A key not listed
         * here is a refused meter.
         */
        val ALLOWED_TAG_KEYS: Set<String> =
            setOf(
                "entry_type",
                "outcome",
                "reason",
                "stage",
                "check",
                "trigger",
                "status",
                "transition",
                "kind",
                "error",
                "module.identifier",
            )

        /**
         * The most distinct values one allowed key may take across the meters under one guarded
         * prefix. A closed enum never reaches it; the cap is the bound if a future writer does.
         */
        const val MAX_DISTINCT_VALUES_PER_KEY: Int = 64

        /** The meter names the guard applies to: accounting, and the business-date meters. */
        private val GUARDED_PREFIXES: List<String> =
            listOf("finaxis.accounting.", "finaxis.lifecycle.business_date.")
    }
}
