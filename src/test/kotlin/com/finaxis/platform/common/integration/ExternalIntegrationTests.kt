package com.finaxis.platform.common.integration

import com.finaxis.platform.ignoringFailure
import io.github.resilience4j.bulkhead.BulkheadConfig
import io.github.resilience4j.bulkhead.BulkheadFullException
import io.github.resilience4j.bulkhead.BulkheadRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.springframework.cloud.client.circuitbreaker.CircuitBreakerFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** One guarded attempt per call, with the breaker and time limit `application.yaml` configures. */
class ExternalIntegrationTests {
    private val registry = SimpleMeterRegistry()

    @Test
    fun `a call returns its result, and every failure leaves with a kind and is counted`() {
        val integration = integration(ImmediateCircuitBreakers())
        val unexpected = IllegalStateException("anything")
        val known = TestFailure(IntegrationFailureKind.REJECTED)

        assertEquals("answer", integration.call { "answer" })
        val classified = failureOf(integration) { throw unexpected }
        assertEquals(IntegrationFailureKind.UNAVAILABLE, classified.kind)
        assertSame(unexpected, classified.cause)
        assertSame(known, failureOf(integration) { throw known })

        assertEquals(1, calls("success"))
        assertEquals(1, calls("unavailable"))
        assertEquals(1, calls("rejected"))
    }

    @Test
    fun `a service that takes every permit makes the next call fail instead of queueing`() {
        val integration = integration(ImmediateCircuitBreakers())
        val inside = CountDownLatch(CONCURRENCY)
        val release = CountDownLatch(1)
        Executors.newFixedThreadPool(CONCURRENCY).use { pool ->
            repeat(CONCURRENCY) {
                pool.submit {
                    integration.call {
                        inside.countDown()
                        release.await()
                    }
                }
            }
            assertTrue(inside.await(10, TimeUnit.SECONDS))
            try {
                val busy = failureOf(integration) { "never runs" }
                assertIs<BulkheadFullException>(busy.cause)
            } finally {
                release.countDown()
            }
        }
        assertEquals("answer", integration.call { "answer" })
    }

    @Test
    fun `our own excess of calls does not open the circuit`() {
        withConfiguredCircuitBreakers(
            "resilience4j.bulkhead.instances.smtp.max-concurrent-calls=1",
            "resilience4j.bulkhead.instances.smtp.max-wait-duration=0",
        ) { breakers, bulkheads ->
            val integration = integration(breakers, "smtp", bulkheads)

            integration.call {
                repeat(WINDOW) {
                    assertIs<BulkheadFullException>(
                        failureOf(integration) { "never runs" }.cause,
                    )
                }
            }

            assertEquals("answer", integration.call { "answer" })
        }
    }

    @Test
    fun `rejected requests never open the configured circuit and an outage does`() {
        listOf("keycloakAdmin", "smtp", "documentStore").forEach { name ->
            withConfiguredCircuitBreakers { breakers, bulkheads ->
                val integration = integration(breakers, name, bulkheads)
                repeat(WINDOW) {
                    fail(integration, IntegrationFailureKind.REJECTED)
                    fail(integration, IntegrationFailureKind.CONFLICT)
                }
                assertEquals("answer", integration.call { "answer" }, name)

                repeat(WINDOW) {
                    fail(integration, IntegrationFailureKind.UNAVAILABLE)
                }
                var reached = false
                failureOf(integration) { reached = true }
                assertEquals(false, reached, "$name lets a call through an open circuit")
            }
        }
    }

    @Test
    fun `a call over the time limit fails instead of holding its job`() {
        withConfiguredCircuitBreakers(
            "resilience4j.timelimiter.instances.smtp.timeout-duration=200ms",
        ) { breakers, bulkheads ->
            val failure =
                failureOf(integration(breakers, "smtp", bulkheads)) { Thread.sleep(10_000) }

            assertEquals(IntegrationFailureKind.UNAVAILABLE, failure.kind)
        }
    }

    @Test
    fun `a call that outlives its time limit keeps its place until it really ends`() {
        withConfiguredCircuitBreakers(
            "resilience4j.timelimiter.instances.smtp.timeout-duration=200ms",
            // Shorter than the time limit, so that a full bulkhead is what refuses.
            "resilience4j.bulkhead.instances.smtp.max-wait-duration=0",
            // Only the limit on concurrent calls may refuse here, not an open circuit.
            "resilience4j.circuitbreaker.instances.smtp.minimum-number-of-calls=1000",
            "resilience4j.circuitbreaker.instances.smtp.sliding-window-size=1000",
        ) { breakers, bulkheads ->
            val integration = integration(breakers, "smtp", bulkheads)
            val places = bulkheads.bulkhead("smtp").metrics
            val release = CountDownLatch(1)
            try {
                // A paused test JVM can reach the limit before a call has begun; it holds no place.
                awaitUntil {
                    failureOf(integration) { awaitUninterruptibly(release) }
                    places.availableConcurrentCalls == 0
                }
                val refusal =
                    generateSequence { failureOf(integration) { "never runs" }.cause }
                        .first { it !is TimeoutException }
                assertIs<BulkheadFullException>(refusal)
            } finally {
                release.countDown()
            }
            awaitUntil { places.availableConcurrentCalls == CONCURRENCY }
        }
    }

    private fun awaitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!condition()) {
            assertTrue(System.nanoTime() < deadline, "still not so after 20 seconds")
            Thread.sleep(10)
        }
    }

    /** Waits as a blocking socket does, which a cancelled call cannot interrupt. */
    private fun awaitUninterruptibly(latch: CountDownLatch) {
        while (latch.count > 0) ignoringFailure { latch.await() }
    }

    private fun integration(
        breakers: CircuitBreakerFactory<*, *>,
        name: String = NAME,
        bulkheads: BulkheadRegistry = BulkheadRegistry.of(FOUR_AT_ONCE),
    ) = ExternalIntegration(name, breakers, bulkheads.bulkhead(name), registry) {
        TestFailure(IntegrationFailureKind.UNAVAILABLE, it)
    }

    private fun fail(
        integration: ExternalIntegration,
        kind: IntegrationFailureKind,
    ) = failureOf(integration) { throw TestFailure(kind) }

    private fun failureOf(
        integration: ExternalIntegration,
        action: () -> Any,
    ): TestFailure = assertFailsWith<TestFailure> { integration.call(action = action) }

    private fun calls(outcome: String): Long =
        registry
            .get("finaxis.integration.calls")
            .tags("integration", NAME, "outcome", outcome)
            .timer()
            .count()

    private class TestFailure(
        kind: IntegrationFailureKind,
        cause: Throwable? = null,
    ) : IntegrationException(kind, "test failure", cause, null)

    private companion object {
        const val NAME = "test"
        const val CONCURRENCY = 4
        const val WINDOW = 20
        val FOUR_AT_ONCE: BulkheadConfig =
            BulkheadConfig.custom().maxConcurrentCalls(CONCURRENCY).build()
    }
}
