package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.application.observability.AccountingTelemetry
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.common.application.ConflictException
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micrometer.observation.ObservationRegistry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.dao.ConcurrencyFailureException
import org.springframework.retry.annotation.EnableRetry
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/**
 * The boundary's transaction counters (ADR 0052, decision 1), against the proxied boundary.
 *
 * Spring Retry acts only through the Spring proxy, so each test runs in a small context that
 * carries `@EnableRetry`, the real [PostingTransactionBoundary] and
 * [SerializablePostingTransaction]
 * without transaction management. The work lambda stands in for the transaction: it throws a
 * serialization failure on the first run and succeeds on the second, which is exactly the
 * sequence a `40001` produces, and the boundary's counters are read from a fresh registry per test.
 */
class PostingTransactionBoundaryTelemetryTests {
    private lateinit var registry: MeterRegistry
    private lateinit var context: AnnotationConfigApplicationContext
    private lateinit var boundary: PostingTransactionBoundary

    @BeforeEach
    fun startContext() {
        context = AnnotationConfigApplicationContext(BoundaryHarness::class.java)
        registry = context.getBean(MeterRegistry::class.java)
        boundary = context.getBean(PostingTransactionBoundary::class.java)
    }

    @AfterEach
    fun closeContext() {
        context.close()
    }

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

        assertSame(refusal, thrown, "the recovery matches on type, so the instance must be kept")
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

    private fun transactions(outcome: String): Double =
        registry
            .find("finaxis.accounting.posting.transactions")
            .tag("outcome", outcome)
            .counter()
            ?.count() ?: 0.0

    @Configuration(proxyBeanMethods = false)
    @EnableRetry
    class BoundaryHarness {
        @Bean
        fun meterRegistry(): MeterRegistry = SimpleMeterRegistry()

        @Bean
        fun accountingTelemetry(registry: MeterRegistry): AccountingTelemetry =
            AccountingTelemetry(registry, ObservationRegistry.NOOP)

        @Bean
        fun serializablePostingTransaction(): SerializablePostingTransaction =
            SerializablePostingTransaction()

        @Bean
        fun postingTransactionBoundary(
            transaction: SerializablePostingTransaction,
            telemetry: AccountingTelemetry,
        ): PostingTransactionBoundary = PostingTransactionBoundary(transaction, telemetry)
    }
}
