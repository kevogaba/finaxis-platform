package com.finaxis.platform.common.integration

import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import org.springframework.cloud.client.circuitbreaker.CircuitBreakerFactory
import java.util.concurrent.CancellationException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Predicate

/**
 * Guards every call to one external service (ADR 0063, decisions 9 and 10). A call makes one
 * attempt: only the job engine retries.
 *
 * At most [MAX_CONCURRENT] calls run at once in this process, so a slow service cannot occupy
 * every job worker. The circuit breaker and time limiter are the Resilience4j instances named
 * [name] in `application.yaml`. [classify] turns whatever a call throws, an expired deadline and
 * an open circuit included, into the integration's own exception.
 */
class ExternalIntegration(
    private val name: String,
    breakers: CircuitBreakerFactory<*, *>,
    private val registry: MeterRegistry,
    private val classify: (Throwable) -> IntegrationException,
) {
    private val breaker = breakers.create(name)
    private val permits = Semaphore(MAX_CONCURRENT)

    /** Runs [action] once under the guards, or throws what [classifyWith] makes of its failure. */
    @Suppress("TooGenericExceptionCaught") // every failure of the call is classified and counted
    fun <T : Any> call(
        classifyWith: (Throwable) -> IntegrationException = classify,
        action: () -> T,
    ): T {
        val sample = Timer.start(registry)
        var outcome = SUCCESS
        try {
            return guarded(classifyWith, action)
        } catch (ex: IntegrationException) {
            outcome = ex.kind.name.lowercase()
            throw ex
        } finally {
            sample.stop(registry.timer(METER, "integration", name, "outcome", outcome))
        }
    }

    private fun <T : Any> guarded(
        classifyWith: (Throwable) -> IntegrationException,
        action: () -> T,
    ): T {
        if (!permits.tryAcquire(MAX_WAIT_SECONDS, TimeUnit.SECONDS)) {
            throw classifyWith(IntegrationBusyException())
        }
        // Whoever sets this returns the permit: the call when it ends, or this thread when the
        // call never began. A call over the time limit may still be running, so it keeps its own.
        val settled = AtomicBoolean()
        try {
            // Classified inside the breaker, which decides by the kind whether to count it.
            return breaker.run(
                {
                    if (settled.compareAndSet(false, true)) {
                        runCatching(action)
                            .also { permits.release() }
                            .getOrElse { refuse(it, classifyWith) }
                    } else {
                        refuse(CancellationException(), classifyWith)
                    }
                },
                { cause -> refuse(checkNotNull(cause), classifyWith) },
            )
        } finally {
            if (settled.compareAndSet(false, true)) permits.release()
        }
    }

    private fun refuse(
        failure: Throwable,
        classifyWith: (Throwable) -> IntegrationException,
    ): Nothing = throw failure as? IntegrationException ?: classifyWith(failure)

    private companion object {
        const val METER = "finaxis.integration.calls"
        const val SUCCESS = "success"
        const val MAX_CONCURRENT = 4
        const val MAX_WAIT_SECONDS = 2L
    }
}

/** This process already has as many calls to the service in flight as it allows. */
class IntegrationBusyException : RuntimeException()

/**
 * Tells a circuit breaker which failures count towards opening it: those that say the service is
 * struggling, never one user's rejected request. Named in `application.yaml` as each instance's
 * `record-failure-predicate`; anything that is not an [IntegrationException], such as an expired
 * time limit, counts.
 */
class OpensCircuitPredicate : Predicate<Throwable> {
    override fun test(failure: Throwable): Boolean = failure.failureKind.opensCircuit
}
