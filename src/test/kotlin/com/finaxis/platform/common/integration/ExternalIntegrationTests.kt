package com.finaxis.platform.common.integration

import com.finaxis.platform.ignoringFailure
import io.github.resilience4j.springboot.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import io.github.resilience4j.springboot.timelimiter.autoconfigure.TimeLimiterAutoConfiguration
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.cloud.circuitbreaker.resilience4j.Resilience4JAutoConfiguration
import org.springframework.cloud.client.circuitbreaker.CircuitBreakerFactory
import org.springframework.core.io.FileSystemResource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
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
                assertIs<IntegrationBusyException>(busy.cause)
            } finally {
                release.countDown()
            }
        }
        assertEquals("answer", integration.call { "answer" })
    }

    @Test
    fun `rejected requests never open the configured circuit and an outage does`() {
        listOf("keycloakAdmin", "smtp").forEach { name ->
            withConfiguredBreakers { breakers ->
                val integration = integration(breakers, name)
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
        withConfiguredBreakers(
            "resilience4j.timelimiter.instances.smtp.timeout-duration=200ms",
        ) { breakers ->
            val failure = failureOf(integration(breakers, "smtp")) { Thread.sleep(10_000) }

            assertEquals(IntegrationFailureKind.UNAVAILABLE, failure.kind)
        }
    }

    @Test
    fun `a call that outlives its time limit keeps its place until it really ends`() {
        withConfiguredBreakers(
            "resilience4j.timelimiter.instances.smtp.timeout-duration=200ms",
            // Only the limit on concurrent calls may refuse here, not an open circuit.
            "resilience4j.circuitbreaker.instances.smtp.minimum-number-of-calls=20",
        ) { breakers ->
            val integration = integration(breakers, "smtp")
            val release = CountDownLatch(1)
            val ended = CountDownLatch(CONCURRENCY)
            try {
                repeat(CONCURRENCY) {
                    failureOf(integration) {
                        awaitUninterruptibly(release)
                        ended.countDown()
                    }
                }
                assertIs<IntegrationBusyException>(failureOf(integration) { "never runs" }.cause)
            } finally {
                release.countDown()
            }
            assertTrue(ended.await(10, TimeUnit.SECONDS))
            repeat(CONCURRENCY + 1) { assertEquals("answer", integration.call { "answer" }) }
        }
    }

    /** Waits as a blocking socket does, which a cancelled call cannot interrupt. */
    private fun awaitUninterruptibly(latch: CountDownLatch) {
        while (latch.count > 0) ignoringFailure { latch.await() }
    }

    private fun integration(
        breakers: CircuitBreakerFactory<*, *>,
        name: String = NAME,
    ) = ExternalIntegration(name, breakers, registry) {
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

    private fun withConfiguredBreakers(
        vararg overrides: String,
        test: (CircuitBreakerFactory<*, *>) -> Unit,
    ) {
        val yaml =
            YamlPropertySourceLoader()
                .load("application", FileSystemResource("src/main/resources/application.yaml"))
                .first()
        ApplicationContextRunner()
            .withInitializer { it.environment.propertySources.addLast(yaml) }
            .withPropertyValues(*overrides)
            .withConfiguration(
                AutoConfigurations.of(
                    CircuitBreakerAutoConfiguration::class.java,
                    TimeLimiterAutoConfiguration::class.java,
                    Resilience4JAutoConfiguration::class.java,
                ),
            ).run { test(it.getBean(CircuitBreakerFactory::class.java)) }
    }

    private class TestFailure(
        kind: IntegrationFailureKind,
        cause: Throwable? = null,
    ) : IntegrationException(kind, "test failure", cause, null)

    private companion object {
        const val NAME = "test"
        const val CONCURRENCY = 4
        const val WINDOW = 20
    }
}
