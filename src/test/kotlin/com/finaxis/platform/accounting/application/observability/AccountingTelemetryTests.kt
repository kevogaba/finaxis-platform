package com.finaxis.platform.accounting.application.observability

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.finaxis.platform.accounting.ProofSweepRun
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.posting.ReceiptJournal
import com.finaxis.platform.accounting.application.reconciliation.ReconciliationStatus
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.MissingPermissionException
import io.micrometer.common.KeyValue
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micrometer.observation.Observation
import io.micrometer.observation.ObservationHandler
import io.micrometer.observation.tck.TestObservationRegistry
import io.micrometer.observation.tck.TestObservationRegistryAssert
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.slf4j.LoggerFactory
import java.lang.ref.Reference
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.stream.Stream
import kotlin.reflect.full.primaryConstructor
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AccountingTelemetryTests {
    private val registry = SimpleMeterRegistry()
    private val observations = TestObservationRegistry.create()
    private val telemetry = AccountingTelemetry(registry, observations)
    private val logger = LoggerFactory.getLogger(AccountingTelemetry::class.java) as Logger
    private val appender = ListAppender<ILoggingEvent>()

    @BeforeEach
    fun attachAppender() {
        appender.start()
        logger.addAppender(appender)
    }

    @AfterEach
    fun detachAppender() {
        logger.detachAppender(appender)
    }

    @Test
    fun `posting records posted and the entry type tag`() {
        val result = telemetry.posting(PostingEntryKind.STANDARD) { receipt(replayed = false) }

        assertEquals(false, result.replayed)
        assertEquals(1.0, attempts("standard", "posted"))
        assertEquals(0, rejectionsFor("standard").size)
        assertEquals(1L, durationCount("standard", "posted"))
    }

    @Test
    fun `a replayed receipt records outcome replayed`() {
        telemetry.posting(PostingEntryKind.MANUAL) { receipt(replayed = true) }

        assertEquals(1.0, attempts("manual", "replayed"))
        assertEquals(0, rejectionsFor("manual").size)
    }

    @Test
    fun `posting records a rejection reason from the error code`() {
        assertFailsWith<ConflictException> {
            telemetry.posting(PostingEntryKind.STANDARD) {
                throw ConflictException(code = PostingErrorCodes.PERIOD_CLOSED)
            }
        }

        assertEquals(1.0, attempts("standard", "rejected"))
        assertEquals(1.0, rejections("standard", "period_closed"))
    }

    @Test
    fun `an unmapped or dynamic error code is reason other`() {
        val dynamic = "accounting.refused-${UUID.randomUUID()}"
        assertFailsWith<ConflictException> {
            telemetry.posting(PostingEntryKind.REVERSAL) {
                throw ConflictException(code = dynamic)
            }
        }
        assertFailsWith<ConflictException> {
            telemetry.posting(PostingEntryKind.REVERSAL) {
                throw ConflictException(code = "accounting.not_a_known_code")
            }
        }

        assertEquals(2.0, rejections("reversal", "other"))
        assertTrue(
            registry.find(REJECTIONS).counters().all { counter ->
                counter.id.tags.none { it.value.contains(dynamic) }
            },
        )
    }

    @Test
    fun `a prior-period refusal is reason prior_period_denied`() {
        assertFailsWith<MissingPermissionException> {
            telemetry.posting(PostingEntryKind.STANDARD) {
                throw MissingPermissionException(AccountingPermissions.JOURNAL_POST_PRIOR_PERIOD)
            }
        }

        assertEquals(1.0, rejections("standard", "prior_period_denied"))
    }

    @Test
    fun `another missing permission is reason other, not prior_period_denied`() {
        assertFailsWith<MissingPermissionException> {
            telemetry.posting(PostingEntryKind.STANDARD) {
                throw MissingPermissionException("journal.post")
            }
        }

        assertEquals(1.0, rejections("standard", "other"))
        assertEquals(
            emptyList(),
            registry.find(REJECTIONS).tags("reason", "prior_period_denied").counters(),
        )
    }

    @Test
    fun `posting rethrows the identical exception instance`() {
        val refusal = ConflictException(code = PostingErrorCodes.UNBALANCED_POSTING)

        val thrown =
            assertFailsWith<ConflictException> {
                telemetry.posting(PostingEntryKind.STANDARD) { throw refusal }
            }

        assertSame(refusal, thrown)
    }

    @Test
    fun `a non-application failure records outcome error and no rejection`() {
        val failure = IllegalStateException("amount 98765.43 did not balance")

        val thrown =
            assertFailsWith<IllegalStateException> {
                telemetry.posting(PostingEntryKind.STANDARD) { throw failure }
            }

        assertSame(failure, thrown)
        assertEquals(1.0, attempts("standard", "error"))
        assertEquals(1L, durationCount("standard", "error"))
        assertEquals(0, rejectionsFor("standard").size)
    }

    @Test
    fun `stage records an observation tagged with only the stage key`() {
        val stopped = collectStoppedStages()

        val value = telemetry.stage(PostingStage.VALIDATE) { "done" }

        assertEquals("done", value)
        TestObservationRegistryAssert
            .assertThat(observations)
            .hasNumberOfObservationsWithNameEqualTo(STAGE, 1)
            .hasAnObservationWithAKeyValue("stage", "validate")
        assertEquals(listOf(listOf("stage")), stopped.map { it.lowCardinalityKeys })
        assertEquals(emptyList(), stopped.single().highCardinalityKeys)
    }

    @Test
    fun `stage rethrows the identical failure and still stops the observation`() {
        val failure = IllegalArgumentException("boom")

        val thrown =
            assertFailsWith<IllegalArgumentException> {
                telemetry.stage(PostingStage.SETTLE) { throw failure }
            }

        assertSame(failure, thrown)
        TestObservationRegistryAssert
            .assertThat(observations)
            .hasNumberOfObservationsWithNameEqualTo(STAGE, 1)
    }

    @Test
    fun `a stage failure reaches the observation as a message-free stand-in`() {
        val failure = IllegalStateException("journal header (123.45/678.90) does not match")
        val recorded = mutableListOf<Throwable?>()
        observations.observationConfig().observationHandler(
            object : ObservationHandler<Observation.Context> {
                override fun supportsContext(context: Observation.Context) = true

                override fun onStop(context: Observation.Context) {
                    if (context.name == STAGE) recorded += context.error
                }
            },
        )

        val thrown =
            assertFailsWith<IllegalStateException> {
                telemetry.stage(PostingStage.SETTLE) { throw failure }
            }

        assertSame(failure, thrown, "the caller receives the original instance")
        val onObservation = recorded.single()
        assertNotNull(onObservation)
        assertNotSame(failure, onObservation)
        assertEquals("IllegalStateException", onObservation.message)
        assertNull(onObservation.cause)
        assertEquals(0, onObservation.stackTrace.size, "no stack trace is exported")
        assertFalse(onObservation.message.orEmpty().contains("123.45"))
        assertFalse(onObservation.message.orEmpty().contains("678.90"))
        assertFalse(onObservation.message.orEmpty().contains("does not match"))
    }

    @Test
    fun `transaction counts every attempt and one commit`() {
        telemetry.transaction(TransactionOutcome.ATTEMPT)
        telemetry.transaction(TransactionOutcome.ATTEMPT)
        telemetry.transaction(TransactionOutcome.COMMITTED)

        assertEquals(2.0, transactions("attempt"))
        assertEquals(1.0, transactions("committed"))
    }

    @Test
    fun `integrity violation increments the check counter and logs no message text`() {
        val org = UUID.randomUUID()
        val subject = UUID.randomUUID()

        telemetry.integrityViolation(IntegrityCheck.JOURNAL_VERIFICATION, org, subject)

        assertEquals(
            1.0,
            registry
                .get(VIOLATIONS)
                .tags("check", "journal_verification")
                .counter()
                .count(),
        )
        val event = appender.list.single()
        assertEquals("accounting integrity violation", event.formattedMessage)
        assertEquals(org.toString(), event.keyValue("organisation_id"))
        assertEquals(subject.toString(), event.keyValue("subject_id"))
        assertEquals("journal_verification", event.keyValue("check"))
        assertNull(event.throwableProxy)
        assertTrue(event.formattedMessage.none { it.isDigit() })
    }

    @Test
    fun `an integrity violation with no subject logs a null subject key`() {
        telemetry.integrityViolation(IntegrityCheck.TRIAL_BALANCE, UUID.randomUUID())

        assertEquals(null, appender.list.single().keyValue("subject_id"))
    }

    @Test
    fun `the disabled instance runs the block, rethrows and records nothing`() {
        val disabled = AccountingTelemetry.disabled()
        val failure = ConflictException(code = PostingErrorCodes.PERIOD_NOT_FOUND)

        assertEquals(
            "ok",
            disabled.stage(PostingStage.LOCK_ACCOUNTS) { "ok" },
        )
        assertSame(
            failure,
            assertFailsWith<ConflictException> {
                disabled.posting(PostingEntryKind.STANDARD) { throw failure }
            },
        )
        disabled.transaction(TransactionOutcome.COMMITTED)
        disabled.integrityViolation(IntegrityCheck.TRIAL_BALANCE, UUID.randomUUID())
    }

    @Test
    fun `a refusal before the engine records rejected and its reason, and no timer`() {
        telemetry.refused(PostingEntryKind.MANUAL, RejectionReason.UNBALANCED)

        assertEquals(1.0, attempts("manual", "rejected"))
        assertEquals(1.0, rejections("manual", "unbalanced"))
        assertTrue(registry.find(DURATION).timers().isEmpty(), "no duration is timed")
    }

    @Test
    fun `a refusal before the engine adds no meter beyond the attempt and rejection counters`() {
        telemetry.refused(PostingEntryKind.REVERSAL, RejectionReason.REVERSAL_REFUSED)

        assertEquals(
            setOf(ATTEMPTS, REJECTIONS),
            registry.meters.map { it.id.name }.toSet(),
        )
        assertEquals(1.0, attempts("reversal", "rejected"))
        assertEquals(1.0, rejections("reversal", "reversal_refused"))
    }

    @Test
    fun `a reversal whose request conflicts is the already-reversed refusal`() {
        assertFailsWith<ConflictException> {
            telemetry.posting(PostingEntryKind.REVERSAL) {
                throw ConflictException(code = PostingErrorCodes.POSTING_REQUEST_CONFLICT)
            }
        }
        assertFailsWith<ConflictException> {
            telemetry.posting(PostingEntryKind.STANDARD) {
                throw ConflictException(code = PostingErrorCodes.POSTING_REQUEST_CONFLICT)
            }
        }

        assertEquals(1.0, rejections("reversal", "reversal_refused"))
        assertNull(
            registry
                .find(REJECTIONS)
                .tags("entry_type", "reversal", "reason", "request_conflict")
                .counter(),
        )
        assertEquals(1.0, rejections("standard", "request_conflict"))
    }

    @ParameterizedTest(name = "{0} maps to {1}")
    @MethodSource("mappedCodes")
    fun `each mapped error code is its closed reason`(
        code: String,
        expected: RejectionReason,
    ) {
        assertEquals(expected, RejectionReason.of(code))
    }

    @Test
    fun `a null or unknown error code is reason other`() {
        assertEquals(RejectionReason.OTHER, RejectionReason.of(null))
        assertEquals(RejectionReason.OTHER, RejectionReason.of("accounting.invented"))
    }

    @Test
    fun `sweepRun publishes every ProofSweepRun count as a gauge and refreshes last_run`() {
        val clock = MovableClock(T1)
        val timed = AccountingTelemetry(registry, observations, clock)

        timed.sweepRun(distinctRun())

        assertEquals(EXPECTED_FINDINGS, findingGauges())
        assertEquals(T1.epochSecond.toDouble(), lastRunGauge())
        // Gauges read their holders weakly: keep the instance reachable past the reads.
        Reference.reachabilityFence(timed)
    }

    @Test
    fun `the first sweep registers every gauge already holding its value, never a placeholder`() {
        val valueAtRegistration = mutableMapOf<String, Double>()
        registry.config().onMeterAdded { meter ->
            if (meter is Gauge && meter.id.name.startsWith(SWEEP_PREFIX)) {
                val key = meter.id.getTag("kind") ?: meter.id.name
                valueAtRegistration[key] = meter.value()
            }
        }
        val timed = AccountingTelemetry(registry, observations, MovableClock(T1))

        timed.sweepRun(distinctRun())

        assertEquals(
            EXPECTED_FINDINGS + (LAST_RUN to T1.epochSecond.toDouble()),
            valueAtRegistration,
            "each gauge must hold its first value when it is registered",
        )
        assertEquals(EXPECTED_FINDINGS, findingGauges())
        assertEquals(T1.epochSecond.toDouble(), lastRunGauge())
        Reference.reachabilityFence(timed)
    }

    @Test
    fun `a disabled sweep does not refresh last_run`() {
        val clock = MovableClock(T1)
        val timed = AccountingTelemetry(registry, observations, clock)
        timed.sweepRun(distinctRun())

        clock.instant = T2
        timed.sweepRun(ProofSweepRun.NONE)

        assertEquals(T1.epochSecond.toDouble(), lastRunGauge(), "the timestamp is unchanged")
        assertEquals(EXPECTED_FINDINGS, findingGauges(), "no finding moved either")
    }

    @Test
    fun `a sweep that found nothing is still a sweep and refreshes last_run`() {
        val clock = MovableClock(T1)
        val timed = AccountingTelemetry(registry, observations, clock)

        timed.sweepRun(ProofSweepRun(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0))

        assertEquals(T1.epochSecond.toDouble(), lastRunGauge())
    }

    @Test
    fun `the inter-branch findings are published under their own kind tags`() {
        val timed = AccountingTelemetry(registry, observations, MovableClock(T1))

        timed.sweepRun(distinctRun())

        assertEquals(
            36.0,
            registry
                .get(FINDINGS)
                .tags("kind", "inter_branch_organisations")
                .gauge()
                .value(),
        )
        assertEquals(
            37.0,
            registry
                .get(FINDINGS)
                .tags("kind", "inter_branch_violations")
                .gauge()
                .value(),
        )
        Reference.reachabilityFence(timed)
    }

    @Test
    fun `a second sweepRun updates the same gauge, not a new one`() {
        val clock = MovableClock(T1)
        val timed = AccountingTelemetry(registry, observations, clock)
        timed.sweepRun(distinctRun())

        clock.instant = T2
        timed.sweepRun(
            ProofSweepRun(
                controlAccounts = 99,
                matched = 98,
                toleranceMatched = 0,
                breaks = 0,
                projectionUnsound = 0,
                noProvider = 0,
                notEligible = 1,
                failed = 0,
                driftRows = 0,
                openingChainBreaks = 0,
                projectionNotBuilt = 0,
            ),
        )

        assertEquals(
            1,
            registry
                .find(FINDINGS)
                .tags("kind", "control_accounts")
                .gauges()
                .size,
            "one meter per kind",
        )
        assertEquals(
            99.0,
            registry
                .get(FINDINGS)
                .tags("kind", "control_accounts")
                .gauge()
                .value(),
        )
        assertEquals(T2.epochSecond.toDouble(), lastRunGauge())
    }

    @Test
    fun `reconciliationRun counts by trigger and status`() {
        telemetry.reconciliationRun(RunTrigger.MANUAL, ReconciliationOutcome.MATCHED)
        telemetry.reconciliationRun(RunTrigger.SCHEDULED, ReconciliationOutcome.BREAK)
        telemetry.reconciliationRun(RunTrigger.SCHEDULED, ReconciliationOutcome.BREAK)

        assertEquals(1.0, reconciliationRuns("manual", "matched"))
        assertEquals(2.0, reconciliationRuns("scheduled", "break"))
        assertNull(
            registry
                .find(RECONCILIATION_RUNS)
                .tags("trigger", "manual", "status", "break")
                .counter(),
        )
    }

    @Test
    fun `every reconciliation status maps to the outcome of the same name`() {
        ReconciliationStatus.entries.forEach { status ->
            assertEquals(status.name, ReconciliationOutcome.of(status).name)
        }
    }

    @Test
    fun `every count of ProofSweepRun has exactly one finding kind, by its snake_case name`() {
        val countFields =
            ProofSweepRun::class
                .primaryConstructor!!
                .parameters
                .filter { it.type.classifier == Int::class }
                .map { it.name!!.toSnakeCase() }
                .toSet()

        assertEquals(
            countFields,
            SweepFindingKind.entries.map { it.tag() }.toSet(),
            "a new count on ProofSweepRun needs a SweepFindingKind constant",
        )
    }

    private fun distinctRun() =
        ProofSweepRun(
            controlAccounts = 1,
            matched = 2,
            toleranceMatched = 3,
            breaks = 4,
            projectionUnsound = 5,
            noProvider = 6,
            notEligible = 7,
            failed = 8,
            driftRows = 9,
            openingChainBreaks = 10,
            projectionNotBuilt = 11,
            journalOrganisations = 12,
            journalOrganisationsSound = 13,
            journalOrganisationsUnsound = 14,
            journalOrganisationsNotEligible = 15,
            journalProofsFailed = 16,
            unsoundJournals = 17,
            foreignAccounts = 18,
            foreignProjectionSound = 19,
            foreignProjectionUnsound = 20,
            foreignNotEligible = 21,
            foreignProofsFailed = 22,
            foreignDriftRows = 23,
            foreignOpeningChainBreaks = 24,
            foreignProjectionNotBuilt = 25,
            numberingCounterUnsound = 26,
            numberingGapOrganisations = 27,
            numberingGaps = 28,
            postingRuleWindowOrganisations = 29,
            postingRuleWindowViolations = 30,
            realisedFxOrganisations = 31,
            realisedFxViolations = 32,
            yearCloseYears = 33,
            yearCloseOrganisations = 34,
            yearCloseViolations = 35,
            interBranchOrganisations = 36,
            interBranchViolations = 37,
            moduleLedgerOrganisations = 38,
            moduleLedgerViolations = 39,
            projectionOrganisations = 40,
            projectionLaggingOrganisations = 41,
            projectionMaxLagDays = 42,
            projectionFreshnessFailed = 43,
            balanceWatchAccounts = 44,
            suspenseOverThreshold = 45,
            clearingOverThreshold = 46,
            balanceWatchFailed = 47,
            subledgerPositionsUnsound = 48,
            subledgerPositionViolations = 49,
        )

    private fun findingGauges(): Map<String, Double> =
        SweepFindingKind.entries.associate { kind ->
            kind.tag() to
                registry
                    .get(FINDINGS)
                    .tags("kind", kind.tag())
                    .gauge()
                    .value()
        }

    private fun lastRunGauge(): Double = registry.get(LAST_RUN).gauge().value()

    private fun reconciliationRuns(
        trigger: String,
        status: String,
    ): Double =
        registry
            .get(RECONCILIATION_RUNS)
            .tags("trigger", trigger, "status", status)
            .counter()
            .count()

    /** A clock whose instant the test moves, so the timestamp gauge can be shown unchanged. */
    private class MovableClock(
        var instant: Instant,
    ) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = instant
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
            journals = listOf(ReceiptJournal(UUID.randomUUID(), 1L, null)),
        )

    private fun attempts(
        entryType: String,
        outcome: String,
    ): Double =
        registry
            .get(ATTEMPTS)
            .tags("entry_type", entryType, "outcome", outcome)
            .counter()
            .count()

    private fun rejections(
        entryType: String,
        reason: String,
    ): Double =
        registry
            .get(REJECTIONS)
            .tags("entry_type", entryType, "reason", reason)
            .counter()
            .count()

    private fun rejectionsFor(entryType: String) =
        registry
            .find(REJECTIONS)
            .tags("entry_type", entryType)
            .counters()

    private fun durationCount(
        entryType: String,
        outcome: String,
    ): Long =
        registry
            .get(DURATION)
            .tags("entry_type", entryType, "outcome", outcome)
            .timer()
            .count()

    private fun transactions(outcome: String): Double =
        registry
            .get(TRANSACTIONS)
            .tags("outcome", outcome)
            .counter()
            .count()

    private class StoppedStage(
        val lowCardinalityKeys: List<String>,
        val highCardinalityKeys: List<String>,
    )

    /** Registers a handler that captures the key names of each stage observation as it stops. */
    private fun collectStoppedStages(): List<StoppedStage> {
        val stopped = mutableListOf<StoppedStage>()
        observations.observationConfig().observationHandler(
            object : ObservationHandler<Observation.Context> {
                override fun supportsContext(context: Observation.Context) = true

                override fun onStop(context: Observation.Context) {
                    if (context.name == STAGE) {
                        stopped +=
                            StoppedStage(
                                context.lowCardinalityKeyValues.map(KeyValue::getKey),
                                context.highCardinalityKeyValues.map(KeyValue::getKey),
                            )
                    }
                }
            },
        )
        return stopped
    }

    private fun ILoggingEvent.keyValue(key: String): String? =
        keyValuePairs.singleOrNull { it.key == key }?.value?.toString()

    companion object {
        private const val ATTEMPTS = "finaxis.accounting.posting.attempts"
        private const val REJECTIONS = "finaxis.accounting.posting.rejections"
        private const val DURATION = "finaxis.accounting.posting.duration"
        private const val TRANSACTIONS = "finaxis.accounting.posting.transactions"
        private const val VIOLATIONS = "finaxis.accounting.integrity.violations"
        private const val STAGE = "finaxis.accounting.posting.stage"
        private const val RECONCILIATION_RUNS = "finaxis.accounting.reconciliation.runs"
        private const val FINDINGS = "finaxis.accounting.proof_sweep.findings"
        private const val LAST_RUN = "finaxis.accounting.proof_sweep.last_run_epoch_seconds"
        private const val SWEEP_PREFIX = "finaxis.accounting.proof_sweep."
        private val T1: Instant = Instant.parse("2026-12-13T08:00:00Z")
        private val T2: Instant = Instant.parse("2026-12-13T09:00:00Z")

        /** The gauge value each kind must hold after [distinctRun], keyed by its tag. */
        private val EXPECTED_FINDINGS: Map<String, Double> =
            (1..SweepFindingKind.entries.size).associate {
                SweepFindingKind.entries[it - 1].tag() to
                    it.toDouble()
            }

        private fun String.toSnakeCase(): String =
            replace(Regex("([a-z0-9])([A-Z])"), "$1_$2").lowercase()

        @JvmStatic
        fun mappedCodes(): Stream<Arguments> =
            Stream.of(
                Arguments.of(PostingErrorCodes.UNBALANCED_POSTING, RejectionReason.UNBALANCED),
                Arguments.of(PostingErrorCodes.PERIOD_CLOSED, RejectionReason.PERIOD_CLOSED),
                Arguments.of(PostingErrorCodes.PERIOD_NOT_FOUND, RejectionReason.PERIOD_NOT_FOUND),
                Arguments.of(
                    PostingErrorCodes.PERIOD_NOT_YET_OPEN,
                    RejectionReason.PERIOD_NOT_YET_OPEN,
                ),
                Arguments.of(
                    PostingErrorCodes.BUSINESS_DATE_UNAVAILABLE,
                    RejectionReason.BUSINESS_DATE_UNAVAILABLE,
                ),
                Arguments.of(
                    PostingErrorCodes.ACCOUNT_NOT_POSTABLE,
                    RejectionReason.ACCOUNT_NOT_POSTABLE,
                ),
                Arguments.of(
                    PostingErrorCodes.POSTING_RULE_NOT_FOUND,
                    RejectionReason.RULE_NOT_FOUND,
                ),
                Arguments.of(
                    PostingErrorCodes.POSTING_RULE_AMBIGUOUS,
                    RejectionReason.RULE_AMBIGUOUS,
                ),
                Arguments.of(
                    PostingErrorCodes.POSTING_REQUEST_CONFLICT,
                    RejectionReason.REQUEST_CONFLICT,
                ),
                Arguments.of(
                    PostingErrorCodes.JOURNAL_ALREADY_REVERSED,
                    RejectionReason.REVERSAL_REFUSED,
                ),
                Arguments.of(
                    PostingErrorCodes.REVERSAL_NOT_REVERSIBLE,
                    RejectionReason.REVERSAL_REFUSED,
                ),
                Arguments.of(
                    PostingErrorCodes.JOURNAL_SELF_REVERSAL,
                    RejectionReason.REVERSAL_REFUSED,
                ),
                Arguments.of(
                    PostingErrorCodes.REVERSAL_DATE_BEFORE_ORIGINAL,
                    RejectionReason.REVERSAL_REFUSED,
                ),
            )
    }
}
