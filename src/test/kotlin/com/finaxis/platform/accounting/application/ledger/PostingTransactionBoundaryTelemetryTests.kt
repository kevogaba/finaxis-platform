package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.application.observability.AccountingTelemetry
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.common.application.ConflictException
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micrometer.observation.ObservationRegistry
import org.junit.jupiter.api.Test
import org.springframework.dao.ConcurrencyFailureException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The boundary's transaction counters (ADR 0052, decision 1), and what it does and does not retry.
 *
 * The work lambda stands in for the transaction: it throws a serialization failure on the first run
 * and succeeds on the second, which is exactly the sequence a `40001` produces.
 */
class PostingTransactionBoundaryTelemetryTests {
    private val registry = SimpleMeterRegistry()
    private val boundary =
        PostingTransactionBoundary(
            SerializablePostingTransaction(),
            AccountingTelemetry(registry, ObservationRegistry.NOOP),
        )

    @Test
    fun `a retried serialization failure counts two attempts and one committed`() {
        val runs = AtomicInteger()

        val result =
            boundary.execute("Retried posting") {
                if (runs.incrementAndGet() == 1) {
                    throw ConcurrencyFailureException("forced 40001 on the first run")
                }
                "committed"
            }

        assertEquals("committed", result)
        assertEquals(2, runs.get(), "one failure, then one successful run")
        assertEquals(2.0, transactions("attempt"), "every run of the body is an attempt")
        assertEquals(1.0, transactions("committed"), "only the run that commits counts committed")
        assertEquals(0.0, transactions("retries_exhausted"))
    }

    @Test
    fun `an exhausted budget counts retries_exhausted`() {
        val runs = AtomicInteger()

        assertFailsWith<ConflictException> {
            boundary.execute("Exhausting posting") {
                runs.incrementAndGet()
                throw ConcurrencyFailureException("forced 40001 on every run")
            }
        }

        assertEquals(PostingRetryPolicy.MAX_ATTEMPTS, runs.get())
        assertEquals(PostingRetryPolicy.MAX_ATTEMPTS.toDouble(), transactions("attempt"))
        assertEquals(1.0, transactions("retries_exhausted"), "the budget is spent once")
        assertEquals(0.0, transactions("committed"))
    }

    @Test
    fun `a refusal counts refused and the same exception propagates`() {
        val refusal =
            ConflictException(
                code = PostingErrorCodes.PERIOD_CLOSED,
                safeDetail = "The fiscal period covering the posting date is not open.",
            )
        val runs = AtomicInteger()

        val thrown =
            assertFailsWith<ConflictException> {
                boundary.execute("Refused posting") {
                    runs.incrementAndGet()
                    throw refusal
                }
            }

        assertSame(refusal, thrown, "the caller gets the very refusal that was thrown")
        assertEquals(1, runs.get(), "an accounting refusal is never retried")
        assertEquals(1.0, transactions("attempt"))
        assertEquals(1.0, transactions("refused"))
        assertEquals(0.0, transactions("committed"))
        assertEquals(0.0, transactions("error"))
    }

    @Test
    fun `a failure that is not an accounting refusal counts error`() {
        val failure = IllegalStateException("not an accounting refusal")

        val thrown =
            assertFailsWith<IllegalStateException> {
                boundary.execute("Failing posting") { throw failure }
            }

        assertSame(failure, thrown)
        assertEquals(1.0, transactions("error"))
        assertEquals(0.0, transactions("refused"))
    }

    @Test
    fun `a refusal caused by a lost race is not retried`() {
        val refusal =
            ConflictException(
                code = PostingErrorCodes.PERIOD_CLOSED,
                safeDetail = "The fiscal period covering the posting date is not open.",
                cause = ConcurrencyFailureException("40001 the refusal already answered"),
            )
        val runs = AtomicInteger()

        val thrown =
            assertFailsWith<ConflictException> {
                boundary.execute("Refused posting") {
                    runs.incrementAndGet()
                    throw refusal
                }
            }

        assertSame(refusal, thrown)
        assertEquals(1, runs.get())
    }

    @Test
    fun `the wait between attempts is random within its bounds and never grows`() {
        val waits =
            List(SAMPLES) {
                val backOff = PostingRetryPolicy.POLICY.backOff.start()
                List(PostingRetryPolicy.MAX_ATTEMPTS - 1) { backOff.nextBackOff() }
            }
        val bounds = PostingRetryPolicy.MIN_BACKOFF_MILLIS..PostingRetryPolicy.MAX_BACKOFF_MILLIS
        val middle = (bounds.first + bounds.last) / 2

        assertTrue(waits.flatten().all { it in bounds }, "saw ${waits.flatten().toSortedSet()}")
        listOf(waits.map { it.first() }, waits.map { it.last() }).forEach { sameRetry ->
            assertTrue(sameRetry.any { it < middle } && sameRetry.any { it > middle })
        }
    }

    private fun transactions(outcome: String): Double =
        registry
            .find("finaxis.accounting.posting.transactions")
            .tag("outcome", outcome)
            .counter()
            ?.count() ?: 0.0

    private companion object {
        const val SAMPLES = 200
    }
}
