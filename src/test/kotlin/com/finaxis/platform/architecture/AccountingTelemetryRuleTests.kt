package com.finaxis.platform.architecture

import com.finaxis.platform.accounting.application.observability.AccountingTelemetry
import com.finaxis.platform.accounting.application.observability.IntegrityCheck
import com.finaxis.platform.accounting.application.observability.PostingEntryKind
import com.finaxis.platform.accounting.application.observability.PostingStage
import com.finaxis.platform.accounting.application.observability.TransactionOutcome
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.common.application.ConflictException
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micrometer.observation.ObservationRegistry
import org.junit.jupiter.api.Test
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `AccountingTelemetry` is the only place in accounting that touches Micrometer, and the tags it
 * writes come from a closed set (ADR 0052, decision 2). These rules hold it to that:
 *
 * - a source scan: no accounting file outside `application/observability` imports `io.micrometer`,
 *   so a meter cannot be written around the closed API. The scan is paired with a positive control
 *   that the observability package does import it, because an empty offender list means nothing
 *   from a scan that has stopped seeing imports;
 * - a runtime rule: every meter the public API registers carries only the allow-listed tag keys,
 *   and every tag value is a lower-case closed-enum name, never an identifier, a digit string or
 *   an address.
 */
class AccountingTelemetryRuleTests {
    @Test
    fun `only the observability package imports micrometer inside accounting`() {
        val accountingSources = File(ACCOUNTING_SOURCE_ROOT).walkTopDown().filter { it.isFile }
        val offenders =
            accountingSources
                .filter { it.extension == "kt" }
                .filterNot { it.invariantPath().contains(OBSERVABILITY_PACKAGE_PATH) }
                // A MeterFilter bean is registration wiring, not a writer: ADR 0052, decision 2.
                .filterNot { it.invariantPath().endsWith(GUARD_PATH) }
                // The module configuration names the two registries to build the telemetry bean:
                // wiring, not a writer, and the only place Spring's registry types are named.
                .filterNot { it.invariantPath().endsWith(CONFIG_PATH) }
                .filter { file -> file.readText().contains(MICROMETER_IMPORT) }
                .map { it.invariantPath() }
                .sorted()
                .toList()

        assertEquals(
            emptyList(),
            offenders,
            "Only $OBSERVABILITY_PACKAGE_PATH may import io.micrometer inside accounting: " +
                "AccountingTelemetry's closed API is what keeps a high-cardinality tag from " +
                "being written (ADR 0052, decision 2).",
        )
    }

    @Test
    fun `the observability package does import micrometer, so the scan sees imports`() {
        val telemetry =
            File("$ACCOUNTING_SOURCE_ROOT/$OBSERVABILITY_PACKAGE_PATH/AccountingTelemetry.kt")

        assertTrue(telemetry.isFile, "AccountingTelemetry.kt not found at ${telemetry.path}")
        assertTrue(telemetry.readText().contains(MICROMETER_IMPORT))
    }

    @Test
    fun `every meter the public api registers carries only allow-listed tags with closed values`() {
        val registry = SimpleMeterRegistry()
        val telemetry = AccountingTelemetry(registry, ObservationRegistry.NOOP)
        val sentinelOrganisation = UUID.randomUUID()

        PostingEntryKind.entries.forEach { kind ->
            telemetry.posting(kind) { receipt(replayed = false) }
            telemetry.posting(kind) { receipt(replayed = true) }
            refuse(telemetry, kind, ConflictException(code = PostingErrorCodes.PERIOD_CLOSED))
            refuse(
                telemetry,
                kind,
                ConflictException(code = "accounting.dynamic-$sentinelOrganisation"),
            )
            refuse(telemetry, kind, IllegalStateException("12345.67"))
        }
        PostingStage.entries.forEach { telemetry.stage(it) { } }
        TransactionOutcome.entries.forEach { telemetry.transaction(it) }
        IntegrityCheck.entries.forEach { telemetry.integrityViolation(it, sentinelOrganisation) }

        val accountingMeters =
            registry.meters.filter {
                it.id.name.startsWith(
                    "finaxis.accounting.",
                )
            }
        assertTrue(accountingMeters.isNotEmpty(), "the rule must see the meters it polices")

        val tagKeyOffenders =
            accountingMeters.flatMap { meter ->
                meter.id.tags
                    .map { it.key }
                    .filterNot { it in ALLOWED_TAG_KEYS }
                    .map { "${meter.id.name} key $it" }
            }
        assertEquals(emptyList(), tagKeyOffenders, "tag keys outside the allow-list")

        val writtenByAccounting =
            accountingMeters.flatMap { meter -> meter.id.tags.map { it.key } }.toSet() -
                FRAMEWORK_KEYS
        assertEquals(
            emptyList(),
            (writtenByAccounting - WRITTEN_KEYS).toList(),
            "accounting code wrote a key outside its nine",
        )

        val tagValueOffenders =
            accountingMeters.flatMap { meter ->
                meter.id.tags
                    .filterNot { tag ->
                        if (tag.key == "error") {
                            EXCEPTION_CLASS_VALUE.matches(tag.value)
                        } else {
                            CLOSED_VALUE.matches(tag.value)
                        }
                    }.map { "${meter.id.name} ${it.key}=${it.value}" }
            }
        assertEquals(emptyList(), tagValueOffenders, "tag values that are not closed-enum names")

        val allText = accountingMeters.joinToString("\n") { it.id.toString() }
        assertFalse(allText.contains(sentinelOrganisation.toString()), "an identifier leaked")
        assertFalse(UUID_PATTERN.containsMatchIn(allText), "a UUID reached a meter")
        assertFalse(allText.contains("@"), "an address reached a meter")
        assertFalse(DECIMAL_AMOUNT.containsMatchIn(allText), "an amount reached a meter")
    }

    /** Runs a posting that fails with [failure], as a caller's refused or failed posting would. */
    private fun refuse(
        telemetry: AccountingTelemetry,
        kind: PostingEntryKind,
        failure: Throwable,
    ) {
        runCatching { telemetry.posting(kind) { throw failure } }
    }

    private fun receipt(replayed: Boolean) =
        PostingReceipt(
            postingRequestId = UUID.randomUUID(),
            journalEntryId = UUID.randomUUID(),
            journalReference = "JRN-1",
            businessDate = LocalDate.of(2026, 12, 1),
            postedAt = Instant.parse("2026-12-01T00:00:00Z"),
            lineCount = 2,
            replayed = replayed,
        )

    private fun File.invariantPath(): String = path.replace('\\', '/')

    private companion object {
        const val ACCOUNTING_SOURCE_ROOT = "src/main/kotlin/com/finaxis/platform/accounting"
        const val OBSERVABILITY_PACKAGE_PATH = "application/observability/"
        const val GUARD_PATH = "accounting/config/AccountingObservabilityGuard.kt"
        const val CONFIG_PATH = "accounting/config/AccountingModuleConfiguration.kt"
        const val MICROMETER_IMPORT = "import io.micrometer"

        val ALLOWED_TAG_KEYS =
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

        /** The keys accounting code writes itself; the other two are framework-added. */
        val WRITTEN_KEYS =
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
            )

        /** Keys added by the framework to observation timers, not by accounting code. */
        val FRAMEWORK_KEYS = setOf("error", "module.identifier")

        val CLOSED_VALUE = Regex("^[a-z_]+$")

        /**
         * The `error` tag's value: `none`, or the simple name of an exception class (for example
         * `ConflictException`). Digits-only, identifier-shaped or address-shaped values fail it.
         */
        val EXCEPTION_CLASS_VALUE = Regex("^(none|[A-Z][A-Za-z0-9_]*)$")
        val UUID_PATTERN =
            Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
        val DECIMAL_AMOUNT = Regex("\\d+\\.\\d{2}")
    }
}
