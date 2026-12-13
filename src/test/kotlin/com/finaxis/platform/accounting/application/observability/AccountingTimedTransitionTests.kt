package com.finaxis.platform.accounting.application.observability

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.common.application.ConflictException
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micrometer.observation.ObservationRegistry
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/**
 * The fiscal-period transition and projection build meters of [AccountingTelemetry] (ADR 0052,
 * decision 1): each timed call records its outcome and duration, a refusal is told apart from a
 * failure, and every exception is rethrown as the same instance.
 */
class AccountingTimedTransitionTests {
    private val registry = SimpleMeterRegistry()
    private val telemetry = AccountingTelemetry(registry, ObservationRegistry.NOOP)

    @Test
    fun `a refused close records transition close outcome refused`() {
        assertFailsWith<ConflictException> {
            telemetry.timedPeriodTransition(FiscalPeriodTransition.CLOSE) {
                throw ConflictException(code = PostingErrorCodes.PERIOD_CLOSED)
            }
        }

        assertEquals(1.0, periodTransitions("close", "refused"))
        assertEquals(1L, periodTransitionDurations("close", "refused"))
        assertEquals(0.0, periodTransitionsOrZero("close", "error"))
    }

    @Test
    fun `an unexpected failure records error`() {
        assertFailsWith<IllegalStateException> {
            telemetry.timedPeriodTransition(FiscalPeriodTransition.LOCK) {
                throw IllegalStateException("period 2026-08 failed")
            }
        }

        assertEquals(1.0, periodTransitions("lock", "error"))
        assertEquals(0.0, periodTransitionsOrZero("lock", "refused"))
    }

    @Test
    fun `a successful transition records succeeded and times it`() {
        val value = telemetry.timedPeriodTransition(FiscalPeriodTransition.APPROVE_CLOSE) { 42 }

        assertEquals(42, value)
        assertEquals(1.0, periodTransitions("approve_close", "succeeded"))
        assertEquals(1L, periodTransitionDurations("approve_close", "succeeded"))
    }

    @Test
    fun `the same exception instance is rethrown by a timed transition`() {
        val refusal = ConflictException(code = PostingErrorCodes.PERIOD_TRANSITION_NOT_ALLOWED)

        val thrown =
            assertFailsWith<ConflictException> {
                telemetry.timedPeriodTransition(FiscalPeriodTransition.REOPEN) { throw refusal }
            }

        assertSame(refusal, thrown)
    }

    @Test
    fun `periodTransition records the duration it is given`() {
        telemetry.periodTransition(
            FiscalPeriodTransition.OPEN,
            PeriodTransitionOutcome.SUCCEEDED,
            Duration.ofMillis(250),
        )

        val timer =
            registry
                .get(TRANSITION_DURATION)
                .tags("transition", "open", "outcome", "succeeded")
                .timer()
        assertEquals(1L, timer.count())
        assertEquals(250.0, timer.totalTime(TimeUnit.MILLISECONDS), 0.001)
    }

    @Test
    fun `a successful projection build records succeeded and times it`() {
        val value = telemetry.timedProjectionBuild(ProjectionBuildKind.SETTLE_DAY) { "built" }

        assertEquals("built", value)
        assertEquals(1.0, projectionBuilds("settle_day", "succeeded"))
        assertEquals(1L, projectionBuildDurations("settle_day", "succeeded"))
    }

    @Test
    fun `a failed projection build records failed and rethrows the same instance`() {
        val failure = IllegalStateException("drift in 2026-08-10")

        val thrown =
            assertFailsWith<IllegalStateException> {
                telemetry.timedProjectionBuild(ProjectionBuildKind.REBUILD) { throw failure }
            }

        assertSame(failure, thrown)
        assertEquals(1.0, projectionBuilds("rebuild", "failed"))
        assertEquals(1L, projectionBuildDurations("rebuild", "failed"))
    }

    @Test
    fun `a refused rebuild records refused, not failed, and rethrows the same instance`() {
        val refusal = ConflictException(code = PostingErrorCodes.GL_ACCOUNT_NOT_FOUND)

        val thrown =
            assertFailsWith<ConflictException> {
                telemetry.timedProjectionBuild(ProjectionBuildKind.REBUILD) { throw refusal }
            }

        assertSame(refusal, thrown)
        assertEquals(1.0, projectionBuilds("rebuild", "refused"))
        assertEquals(0.0, projectionBuildsOrZero("rebuild", "failed"))
        assertEquals(0.0, projectionBuildsOrZero("rebuild", "succeeded"))
    }

    @Test
    fun `a refused settle records failed, not refused, and rethrows the same instance`() {
        val refusal = ConflictException(code = PostingErrorCodes.FUNCTIONAL_CURRENCY_UNAVAILABLE)

        val thrown =
            assertFailsWith<ConflictException> {
                telemetry.timedProjectionBuild(ProjectionBuildKind.SETTLE_DAY) { throw refusal }
            }

        assertSame(refusal, thrown)
        assertEquals(1.0, projectionBuilds("settle_day", "failed"))
        assertEquals(0.0, projectionBuildsOrZero("settle_day", "refused"))
        assertEquals(0.0, projectionBuildsOrZero("settle_day", "succeeded"))
    }

    @Test
    fun `an unexpected rebuild failure records failed, not refused`() {
        assertFailsWith<IllegalStateException> {
            telemetry.timedProjectionBuild(ProjectionBuildKind.REBUILD) {
                throw IllegalStateException("store unavailable")
            }
        }

        assertEquals(1.0, projectionBuilds("rebuild", "failed"))
        assertEquals(0.0, projectionBuildsOrZero("rebuild", "refused"))
    }

    @Test
    fun `a build that returns early is still a succeeded build`() {
        telemetry.timedProjectionBuild(ProjectionBuildKind.SETTLE_DAY) { Unit }

        assertEquals(1.0, projectionBuilds("settle_day", "succeeded"))
    }

    @Test
    fun `every fiscal period transition and build kind has a closed value`() {
        assertEquals(
            setOf("open", "close", "approve_close", "reopen", "lock"),
            FiscalPeriodTransition.entries.map { it.tag() }.toSet(),
        )
        assertEquals(
            setOf("settle_day", "rebuild"),
            ProjectionBuildKind.entries.map { it.tag() }.toSet(),
        )
    }

    private fun periodTransitions(
        transition: String,
        outcome: String,
    ): Double =
        registry
            .get(TRANSITIONS)
            .tags("transition", transition, "outcome", outcome)
            .counter()
            .count()

    private fun periodTransitionsOrZero(
        transition: String,
        outcome: String,
    ): Double =
        registry
            .find(TRANSITIONS)
            .tags("transition", transition, "outcome", outcome)
            .counter()
            ?.count() ?: 0.0

    private fun periodTransitionDurations(
        transition: String,
        outcome: String,
    ): Long =
        registry
            .get(TRANSITION_DURATION)
            .tags("transition", transition, "outcome", outcome)
            .timer()
            .count()

    private fun projectionBuilds(
        kind: String,
        outcome: String,
    ): Double =
        registry
            .get(BUILDS)
            .tags("kind", kind, "outcome", outcome)
            .counter()
            .count()

    private fun projectionBuildsOrZero(
        kind: String,
        outcome: String,
    ): Double =
        registry
            .find(BUILDS)
            .tags("kind", kind, "outcome", outcome)
            .counter()
            ?.count() ?: 0.0

    private fun projectionBuildDurations(
        kind: String,
        outcome: String,
    ): Long =
        registry
            .get(BUILD_DURATION)
            .tags("kind", kind, "outcome", outcome)
            .timer()
            .count()

    private companion object {
        const val TRANSITIONS = "finaxis.accounting.period.transitions"
        const val TRANSITION_DURATION = "finaxis.accounting.period.transition.duration"
        const val BUILDS = "finaxis.accounting.projection.builds"
        const val BUILD_DURATION = "finaxis.accounting.projection.build.duration"
    }
}
