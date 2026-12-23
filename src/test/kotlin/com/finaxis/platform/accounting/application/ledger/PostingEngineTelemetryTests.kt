package com.finaxis.platform.accounting.application.ledger

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.finaxis.platform.accounting.application.observability.AccountingTelemetry
import com.finaxis.platform.accounting.application.observability.IntegrityCheck
import com.finaxis.platform.accounting.application.observability.PostingStage
import com.finaxis.platform.accounting.application.observability.tag
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import io.micrometer.common.KeyValue
import io.micrometer.observation.Observation
import io.micrometer.observation.ObservationHandler
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The posting engine's telemetry (ADR 0052, decisions 1, 4 and 9), driven through the shared
 * fixture: one attempt counter per call by entry type and outcome, a rejection counter by reason,
 * one stage observation per engine stage, the integrity counter and log for a failed header
 * verification, and a refusal rethrown as the same instance.
 */
class PostingEngineTelemetryTests : PostingEngineTestFixture() {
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
    fun `a posted journal records attempt posted`() {
        engine.post(request(), explicit(legs()))

        assertEquals(1.0, attempts("standard", "posted"))
        assertEquals(0.0, attempts("standard", "error"))
        assertEquals(1L, durationCount("standard", "posted"))
    }

    @Test
    fun `a replay records replayed`() {
        engine.post(request(), explicit(legs()))
        journals.commitClaims()

        engine.post(request(), explicit(legs()))

        assertEquals(1.0, attempts("standard", "posted"))
        assertEquals(1.0, attempts("standard", "replayed"))
    }

    @Test
    fun `an unbalanced package records rejected unbalanced`() {
        val failure =
            assertFailsWith<InvalidOperationException> {
                engine.post(request(), explicit(legs(credit = "99.00")))
            }

        assertEquals(PostingErrorCodes.UNBALANCED_POSTING, failure.code)

        assertEquals(1.0, attempts("standard", "rejected"))
        assertEquals(1.0, rejections("standard", "unbalanced"))
        assertNothingWritten()
    }

    @Test
    fun `a closed period records rejected period_closed`() {
        periods.locked = snapshot(FiscalPeriodStatus.CLOSED)

        val failure =
            assertFailsWith<ConflictException> { engine.post(request(), explicit(legs())) }

        assertEquals(PostingErrorCodes.PERIOD_CLOSED, failure.code)
        assertEquals(1.0, rejections("standard", "period_closed"))
        assertEquals(1.0, attempts("standard", "rejected"))
    }

    @Test
    fun `a missing rule records rejected rule_not_found`() {
        // The rule cases drive the engine with a leg provider that raises the resolver's own error
        // code, so the test reads the reason mapping and not the rule store.
        val missing =
            LegProvider {
                throw ConflictException(
                    code = PostingErrorCodes.POSTING_RULE_NOT_FOUND,
                    safeDetail = "No posting rule resolves.",
                )
            }

        assertFailsWith<ConflictException> { engine.post(request(), missing) }

        assertEquals(1.0, rejections("standard", "rule_not_found"))
    }

    @Test
    fun `an ambiguous rule records rejected rule_ambiguous`() {
        val ambiguous =
            LegProvider {
                throw ConflictException(
                    code = PostingErrorCodes.POSTING_RULE_AMBIGUOUS,
                    safeDetail = "More than one posting rule resolves.",
                )
            }

        assertFailsWith<ConflictException> { engine.post(request(), ambiguous) }

        assertEquals(1.0, rejections("standard", "rule_ambiguous"))
    }

    @Test
    fun `a failed header verification records the integrity counter and rethrows`() {
        journals.dropLastLine = true

        val failure =
            assertFailsWith<IllegalStateException> { engine.post(request(), explicit(legs())) }

        assertEquals(1.0, violations(IntegrityCheck.JOURNAL_VERIFICATION))
        assertEquals(1.0, attempts("standard", "error"))
        assertTrue(failure.message.orEmpty().contains("does not match its lines"), failure.message)

        val logged = appender.list.single()
        val text =
            logged.formattedMessage +
                logged.keyValuePairs.orEmpty().joinToString(" ") { "${it.key}=${it.value}" }
        assertEquals("accounting integrity violation", logged.formattedMessage)
        assertFalse(text.contains("100.00"), "a posted amount reached the log: $text")
        assertFalse(
            text.contains(failure.message.orEmpty()),
            "the exception message reached the log: $text",
        )
        assertFalse(text.contains("does not match its lines"), text)
    }

    @Test
    fun `each stage of a posted journal records one observation`() {
        val stopped = collectStoppedStages()

        engine.post(request(), explicit(legs()))

        val stages = stopped.map { stage -> stage.single { it.key == "stage" }.value }
        assertEquals(
            PostingStage.entries.map { it.tag() }.sorted(),
            stages.sorted(),
            "one observation per stage, and no other",
        )
        stopped.forEach { keys -> assertEquals(listOf("stage"), keys.map(KeyValue::getKey)) }
    }

    @Test
    fun `a refused posting rethrows the identical exception instance`() {
        val refusal =
            ConflictException(
                code = PostingErrorCodes.POSTING_RULE_NOT_FOUND,
                safeDetail = "No posting rule resolves.",
            )

        val thrown =
            assertFailsWith<ConflictException> {
                engine.post(request(), LegProvider { throw refusal })
            }

        assertSame(refusal, thrown)
    }

    /** Registers a handler that keeps the low-cardinality key-values of each stopped stage. */
    private fun collectStoppedStages(): List<List<KeyValue>> {
        val stopped = mutableListOf<List<KeyValue>>()
        observations.observationConfig().observationHandler(
            object : ObservationHandler<Observation.Context> {
                override fun supportsContext(context: Observation.Context) = true

                override fun onStop(context: Observation.Context) {
                    if (context.name == STAGE) {
                        stopped += context.lowCardinalityKeyValues.toList()
                    }
                }
            },
        )
        return stopped
    }

    @Test
    fun `an opening journal records under the opening entry type tag`() {
        engine.post(openingRequest(), explicit(legs()))

        assertEquals(1.0, attempts("opening", "posted"))
        assertEquals(0.0, attempts("standard", "posted"))
    }

    private fun attempts(
        entry: String,
        outcome: String,
    ): Double = counter(ATTEMPTS, "entry_type", entry, "outcome", outcome)

    private fun rejections(
        entry: String,
        reason: String,
    ): Double = counter(REJECTIONS, "entry_type", entry, "reason", reason)

    private fun violations(check: IntegrityCheck): Double =
        counter(VIOLATIONS, "check", check.tag())

    private fun durationCount(
        entry: String,
        outcome: String,
    ): Long =
        meters
            .find(DURATION)
            .tags("entry_type", entry, "outcome", outcome)
            .timer()
            ?.count() ?: 0L

    private fun counter(
        name: String,
        vararg tags: String,
    ): Double =
        meters
            .find(name)
            .tags(*tags)
            .counter()
            ?.count() ?: 0.0

    private companion object {
        const val ATTEMPTS = "finaxis.accounting.posting.attempts"
        const val REJECTIONS = "finaxis.accounting.posting.rejections"
        const val DURATION = "finaxis.accounting.posting.duration"
        const val VIOLATIONS = "finaxis.accounting.integrity.violations"
        const val STAGE = "finaxis.accounting.posting.stage"
    }
}
