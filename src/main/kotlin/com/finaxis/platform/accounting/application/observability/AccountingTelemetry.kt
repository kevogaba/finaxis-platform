package com.finaxis.platform.accounting.application.observability

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.MissingPermissionException
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micrometer.observation.Observation
import io.micrometer.observation.ObservationRegistry
import org.slf4j.LoggerFactory
import java.util.UUID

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
 * @property registry where the counters and timers are registered.
 * @property observations where the posting stage observations are started.
 */
class AccountingTelemetry(
    private val registry: MeterRegistry,
    private val observations: ObservationRegistry,
) {
    private val logger = LoggerFactory.getLogger(AccountingTelemetry::class.java)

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
