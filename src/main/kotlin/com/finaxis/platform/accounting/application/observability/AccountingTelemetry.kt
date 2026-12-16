package com.finaxis.platform.accounting.application.observability

import com.finaxis.platform.accounting.ProofSweepRun
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.MissingPermissionException
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micrometer.observation.Observation
import io.micrometer.observation.ObservationRegistry
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * The only place in accounting that writes Micrometer meters and observations (ADR 0052).
 *
 * Its API takes the enums of `TelemetryVocabulary.kt`, never a string or an identifier, so a
 * high-cardinality value (an organisation, an account, an amount, a source reference) cannot be
 * written as a tag by mistake. A meter is looked up on each call, as the email gateway does, so no
 * state is held beyond the registry. Units are stated on every counter (`{posting}`,
 * `{transaction}`, `{violation}`); timers export in seconds.
 *
 * Two identifiers reach a log line from [integrityViolation], and only there: the organisation and
 * the optional subject, as key-values. Neither becomes a tag.
 *
 * Gauges are registered once per instance and read a value this class holds, because Micrometer
 * keeps a gauge's source only weakly. So one instance serves one registry: a second instance over
 * the same registry would find the first one's gauges already registered and never update them.
 * The application has one instance, the module configuration's bean.
 *
 * @property registry where the counters, timers and gauges are registered.
 * @property observations where the posting stage observations are started.
 * @property clock the time source of the sweep's last-run timestamp.
 */
class AccountingTelemetry(
    private val registry: MeterRegistry,
    private val observations: ObservationRegistry,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val logger = LoggerFactory.getLogger(AccountingTelemetry::class.java)
    private val findings = ConcurrentHashMap<SweepFindingKind, AtomicInteger>()

    /** The held value of the last-run gauge, registered by the first sweep; guarded by `this`. */
    private var lastSweepEpochSeconds: AtomicLong? = null

    /**
     * Runs one posting [block] and records how it ended: an attempt counter by entry type and
     * outcome, a rejection counter by reason when an accounting refusal ends it, and the duration
     * timer. A replayed receipt is [PostingOutcome.REPLAYED]. The refusal is rethrown as the same
     * instance, because the transaction boundary's recovery matches on its type.
     */
    fun posting(
        kind: PostingEntryKind,
        block: () -> PostingReceipt,
    ): PostingReceipt {
        val sample = Timer.start(registry)
        var outcome = PostingOutcome.ERROR
        try {
            val receipt = block()
            outcome = if (receipt.replayed) PostingOutcome.REPLAYED else PostingOutcome.POSTED
            return receipt
        } catch (refusal: ApplicationException) {
            outcome = PostingOutcome.REJECTED
            counter(
                REJECTIONS,
                UNIT_POSTING,
                "entry_type",
                kind.tag(),
                "reason",
                reasonOf(kind, refusal).tag(),
            ).increment()
            throw refusal
        } finally {
            counter(ATTEMPTS, UNIT_POSTING, "entry_type", kind.tag(), "outcome", outcome.tag())
                .increment()
            sample.stop(
                Timer
                    .builder(DURATION)
                    .tags("entry_type", kind.tag(), "outcome", outcome.tag())
                    .register(registry),
            )
        }
    }

    /**
     * Records one posting refused **before** the engine was reached, such as a manual journal whose
     * lines do not balance or a reversal of a journal already reversed. The engine counts every
     * refusal it raises itself, so a refusal it never sees is counted here, once, and a caller must
     * not also pass it through [posting]: that would count it twice. Writes the attempt and the
     * rejection counters only; no duration is timed, as no posting ran.
     */
    fun refused(
        kind: PostingEntryKind,
        reason: RejectionReason,
    ) {
        counter(
            ATTEMPTS,
            UNIT_POSTING,
            "entry_type",
            kind.tag(),
            "outcome",
            PostingOutcome.REJECTED.tag(),
        ).increment()
        counter(
            REJECTIONS,
            UNIT_POSTING,
            "entry_type",
            kind.tag(),
            "reason",
            reason.tag(),
        ).increment()
    }

    /**
     * Runs one engine [block] as the [stage] observation, so one call yields one timer and one
     * span with the `stage` key only. A failure is recorded on the observation as a [StageFailure]
     * stand-in named for the failure's class, never the failure itself: the OpenTelemetry bridge
     * exports an observation's error message and stack as span attributes, and an engine check's
     * message can embed an amount. The original failure is rethrown as the same instance.
     */
    fun <T> stage(
        stage: PostingStage,
        block: () -> T,
    ): T {
        val observation =
            Observation
                .createNotStarted(STAGE, observations)
                .lowCardinalityKeyValue(STAGE_KEY, stage.tag())
                .start()
        val scope = observation.openScope()
        val outcome = runCatching(block)
        outcome.exceptionOrNull()?.let {
            observation.error(StageFailure(it.javaClass.simpleName))
        }
        scope.close()
        observation.stop()
        return outcome.getOrThrow()
    }

    /**
     * Counts one run of the SERIALIZABLE posting transaction by [outcome]. A retry after a
     * serialization failure counts a further [TransactionOutcome.ATTEMPT]; only the committed run
     * counts [TransactionOutcome.COMMITTED].
     */
    fun transaction(outcome: TransactionOutcome) {
        counter(TRANSACTIONS, UNIT_TRANSACTION, "outcome", outcome.tag()).increment()
    }

    /**
     * Records one failed invariant [check]: an integrity-violation counter by check, and one
     * fixed-message `ERROR` log with the check and the identifiers as key-values. The message is
     * never logged, and nor is any amount, since a failed check's message can embed one.
     */
    fun integrityViolation(
        check: IntegrityCheck,
        organisationId: UUID,
        subjectId: UUID? = null,
    ) {
        counter(VIOLATIONS, UNIT_VIOLATION, "check", check.tag()).increment()
        logger
            .atError()
            .addKeyValue("check", check.tag())
            .addKeyValue("organisation_id", organisationId)
            .addKeyValue("subject_id", subjectId?.toString())
            .log(INTEGRITY_MESSAGE)
    }

    /**
     * Counts one completed reconciliation run by the [trigger] that started it and the [outcome]
     * the domain gave it (ADR 0052, decision 14). A refused request ends before a run exists and is
     * not counted here; a failed provider is whatever outcome the domain recorded.
     */
    fun reconciliationRun(
        trigger: RunTrigger,
        outcome: ReconciliationOutcome,
    ) {
        counter(
            RECONCILIATION_RUNS,
            UNIT_RUN,
            "trigger",
            trigger.tag(),
            "status",
            outcome.tag(),
        ).increment()
    }

    /**
     * Counts one foreign leg's declared-rate check by [outcome] (ADR 0054 decision 7). The only tag
     * is the outcome: never a currency, a rate or an account. A leg that a refusal then ends the
     * posting for is counted too, and a retry after a serialization failure counts it again.
     */
    fun exchangeRateCheck(outcome: ExchangeRateCheckOutcome) {
        counter(RATE_CHECKS, UNIT_CHECK, "outcome", outcome.tag()).increment()
    }

    /**
     * Counts one period-end revaluation run by its [outcome] (ADR 0055), as the run's last act. The
     * only tag is the outcome: never a currency, an account, a rate or an amount. A refused run is
     * not counted; a retry after a serialization failure, or a commit that then fails, counts
     * again, as the other posting counters do.
     */
    fun fxRevaluationRun(outcome: FxRevaluationOutcome) {
        counter(FX_REVALUATION_RUNS, UNIT_RUN, "outcome", outcome.tag()).increment()
    }

    /**
     * Publishes one proof sweep's counts as the findings gauges, each holding this run's value,
     * and stamps the time of this sweep (ADR 0052, decisions 5 and 14). A gauge is not a counter,
     * so it carries no exemplar and no finding is counted.
     *
     * A gauge is registered with the value this sweep publishes, never with a placeholder, so an
     * export that runs between registration and the first `set` cannot publish a zero.
     *
     * A disabled sweep returns [ProofSweepRun.NONE] itself, and that instance is ignored: nothing
     * was swept, so neither the findings nor the timestamp may move, or "the job is not running"
     * could never alert. The test is identity, not equality, because a sweep that ran and found
     * nothing returns counts equal to the constant's, and it must still refresh the timestamp.
     */
    fun sweepRun(run: ProofSweepRun) {
        if (run === ProofSweepRun.NONE) {
            return
        }
        SweepFindingKind.entries.forEach { kind ->
            publishFinding(kind, kind.countIn(run))
        }
        publishLastSweep(clock.instant().epochSecond)
    }

    /**
     * Records one fiscal-period transition that ended with [outcome] after [duration]: a counter by
     * transition and outcome, and a timer with the same tags (ADR 0052, decision 14).
     */
    fun periodTransition(
        transition: FiscalPeriodTransition,
        outcome: PeriodTransitionOutcome,
        duration: Duration,
    ) {
        counter(
            TRANSITIONS,
            UNIT_TRANSITION,
            "transition",
            transition.tag(),
            "outcome",
            outcome.tag(),
        ).increment()
        Timer
            .builder(TRANSITION_DURATION)
            .tags("transition", transition.tag(), "outcome", outcome.tag())
            .register(registry)
            .record(duration)
    }

    /**
     * Runs one fiscal-period transition [block] and records how it ended through
     * [periodTransition]: [PeriodTransitionOutcome.SUCCEEDED] when it returns, `REFUSED` when an
     * accounting refusal ([ApplicationException]) is thrown, and `ERROR` for any other failure. The
     * failure is rethrown as the same instance, and nothing is read from its message.
     *
     * The block runs inside the caller's transaction, so this meter wraps the body and not the
     * commit: a commit-time failure after the body returns is recorded as succeeded. Detecting
     * such a failure is the integrity proofs' job, not this meter's.
     *
     * A block must not `return` from the enclosing function: it is a plain lambda, so its last
     * expression is the value. The duration is measured on the monotonic clock and recorded in the
     * `finally`, after the block's own work and before the caller sees the result.
     */
    fun <T> timedPeriodTransition(
        transition: FiscalPeriodTransition,
        block: () -> T,
    ): T =
        measured(
            block = block,
            succeeded = PeriodTransitionOutcome.SUCCEEDED,
            refused = PeriodTransitionOutcome.REFUSED,
            failed = PeriodTransitionOutcome.ERROR,
        ) { outcome, duration -> periodTransition(transition, outcome, duration) }

    /**
     * Records one projection build of [kind] that ended with [outcome] after [duration]: a timer
     * and a counter by kind and outcome (ADR 0027 names build duration as a #53 signal; ADR 0052,
     * decision 14).
     */
    fun projectionBuild(
        kind: ProjectionBuildKind,
        outcome: ProjectionBuildOutcome,
        duration: Duration,
    ) {
        counter(BUILDS, UNIT_BUILD, "kind", kind.tag(), "outcome", outcome.tag()).increment()
        Timer
            .builder(BUILD_DURATION)
            .tags("kind", kind.tag(), "outcome", outcome.tag())
            .register(registry)
            .record(duration)
    }

    /**
     * Runs one projection build [block] of [kind] and records it through [projectionBuild]:
     * [ProjectionBuildOutcome.SUCCEEDED] when it returns. For [ProjectionBuildKind.REBUILD] an
     * accounting refusal ([ApplicationException]) is [ProjectionBuildOutcome.REFUSED], because an
     * operator who asked for it is the caller to blame. For [ProjectionBuildKind.SETTLE_DAY] there
     * is no caller to blame (a background job drives it), so any exception, refusal included, is
     * [ProjectionBuildOutcome.FAILED]. Every exception is rethrown as the same instance. A build
     * with nothing to do returns normally and so counts as succeeded.
     */
    fun <T> timedProjectionBuild(
        kind: ProjectionBuildKind,
        block: () -> T,
    ): T =
        measured(
            block = block,
            succeeded = ProjectionBuildOutcome.SUCCEEDED,
            refused =
                if (kind == ProjectionBuildKind.REBUILD) {
                    ProjectionBuildOutcome.REFUSED
                } else {
                    ProjectionBuildOutcome.FAILED
                },
            failed = ProjectionBuildOutcome.FAILED,
        ) { outcome, duration -> projectionBuild(kind, outcome, duration) }

    /**
     * The one timing and classification every timed transition and build shares. [refused] names
     * the outcome of an [ApplicationException]; [failed] names the outcome of anything else that
     * escapes [block]. The outcome is recorded in `finally`, so an exception that escapes still
     * records, and the original instance is rethrown.
     */
    private fun <O : Any, T> measured(
        block: () -> T,
        succeeded: O,
        refused: O,
        failed: O,
        record: (O, Duration) -> Unit,
    ): T {
        val started = System.nanoTime()
        var outcome: O? = null
        try {
            return block().also { outcome = succeeded }
        } catch (refusal: ApplicationException) {
            outcome = refused
            throw refusal
        } finally {
            record(outcome ?: failed, Duration.ofNanos(System.nanoTime() - started))
        }
    }

    /**
     * Publishes [value] as the findings gauge for [kind]. The gauge is registered on the first use
     * already holding [value]; a later use sets it.
     */
    private fun publishFinding(
        kind: SweepFindingKind,
        value: Int,
    ) {
        findings
            .computeIfAbsent(kind) { key ->
                AtomicInteger(value).also { holder ->
                    Gauge
                        .builder(FINDINGS, holder) { it.get().toDouble() }
                        .baseUnit(UNIT_FINDING)
                        .tags("kind", key.tag())
                        .register(registry)
                }
            }.set(value)
    }

    /**
     * Publishes [epochSeconds] as the last-run gauge. The gauge is registered by the first sweep
     * already holding its value, so it never exports the zero a placeholder would hold.
     */
    @Synchronized
    private fun publishLastSweep(epochSeconds: Long) {
        val existing = lastSweepEpochSeconds
        if (existing != null) {
            existing.set(epochSeconds)
            return
        }
        lastSweepEpochSeconds =
            AtomicLong(epochSeconds).also { holder ->
                Gauge
                    .builder(LAST_SWEEP, holder) { it.get().toDouble() }
                    .baseUnit(UNIT_SECOND)
                    .register(registry)
            }
    }

    /** A counter for [name] and [unit] with the key-value pairs in [tags], registered on use. */
    private fun counter(
        name: String,
        unit: String,
        vararg tags: String,
    ): Counter =
        Counter
            .builder(name)
            .baseUnit(unit)
            .tags(*tags)
            .register(registry)

    /** The factory for the disabled instance, and the refusal-to-reason mapping. */
    companion object {
        private const val ATTEMPTS = "finaxis.accounting.posting.attempts"
        private const val REJECTIONS = "finaxis.accounting.posting.rejections"
        private const val DURATION = "finaxis.accounting.posting.duration"
        private const val TRANSACTIONS = "finaxis.accounting.posting.transactions"
        private const val VIOLATIONS = "finaxis.accounting.integrity.violations"
        private const val STAGE = "finaxis.accounting.posting.stage"
        private const val STAGE_KEY = "stage"
        private const val UNIT_POSTING = "{posting}"
        private const val UNIT_TRANSACTION = "{transaction}"
        private const val UNIT_VIOLATION = "{violation}"
        private const val INTEGRITY_MESSAGE = "accounting integrity violation"
        private const val TRANSITIONS = "finaxis.accounting.period.transitions"
        private const val TRANSITION_DURATION = "finaxis.accounting.period.transition.duration"
        private const val BUILDS = "finaxis.accounting.projection.builds"
        private const val BUILD_DURATION = "finaxis.accounting.projection.build.duration"
        private const val UNIT_TRANSITION = "{transition}"
        private const val UNIT_BUILD = "{build}"
        private const val RECONCILIATION_RUNS = "finaxis.accounting.reconciliation.runs"
        private const val FINDINGS = "finaxis.accounting.proof_sweep.findings"
        private const val LAST_SWEEP = "finaxis.accounting.proof_sweep.last_run_epoch_seconds"
        private const val RATE_CHECKS = "finaxis.accounting.exchange_rate.checks"
        private const val FX_REVALUATION_RUNS = "finaxis.accounting.fx_revaluation.runs"
        private const val UNIT_CHECK = "{check}"
        private const val UNIT_RUN = "{run}"
        private const val UNIT_FINDING = "{finding}"
        private const val UNIT_SECOND = "s"

        /**
         * A telemetry instance that records into a throwaway registry and no observation
         * registry, for fixtures that build the posting engine by hand and assert nothing about it.
         */
        fun disabled(): AccountingTelemetry =
            AccountingTelemetry(SimpleMeterRegistry(), ObservationRegistry.NOOP)

        /**
         * The rejection reason of [refusal] posted as [kind]. A break-glass refusal of the
         * prior-period permission carries the generic `forbidden` code, so it is read from the
         * permission it names. A reversal whose request conflicts with an earlier one is the
         * already-reversed refusal: `JournalReversalService` answers every such conflict with
         * `journal_already_reversed`, so the engine's count names the same refusal. Every other
         * refusal maps by its error code.
         */
        private fun reasonOf(
            kind: PostingEntryKind,
            refusal: ApplicationException,
        ): RejectionReason =
            when {
                refusal is MissingPermissionException &&
                    refusal.permissionCode == AccountingPermissions.JOURNAL_POST_PRIOR_PERIOD -> {
                    RejectionReason.PRIOR_PERIOD_DENIED
                }

                kind == PostingEntryKind.REVERSAL &&
                    refusal.code == PostingErrorCodes.POSTING_REQUEST_CONFLICT -> {
                    RejectionReason.REVERSAL_REFUSED
                }

                else -> {
                    RejectionReason.of(refusal.code)
                }
            }
    }
}

/**
 * The stand-in an observation records for a failed stage (ADR 0052, decision 3). Its message is
 * the simple class name of the failure it replaces, and it carries no cause and no stack trace,
 * because the observation bridge exports both. Its own class name, [StageFailure], is what the
 * `error` tag of the stage timer reads.
 */
private class StageFailure(
    failureClass: String,
) : RuntimeException(failureClass, null, false, false)
