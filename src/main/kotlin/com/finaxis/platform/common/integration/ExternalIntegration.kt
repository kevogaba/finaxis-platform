package com.finaxis.platform.common.integration

import io.github.resilience4j.bulkhead.Bulkhead
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import org.springframework.cloud.client.circuitbreaker.CircuitBreakerFactory
import java.util.function.Predicate

/**
 * Guards every call to one external service (ADR 0063, decisions 9 and 10). A call makes one
 * attempt: only the job engine retries.
 *
 * The guards are Resilience4j's, set in `application.yaml`: the circuit breaker and time limiter
 * named [name], and [bulkhead], the most calls that may run at once in this process, so a slow
 * service cannot occupy every job worker. [classify] turns whatever a call throws, an expired
 * deadline, an open circuit and a full bulkhead included, into the integration's own exception.
 */
class ExternalIntegration(
    private val name: String,
    breakers: CircuitBreakerFactory<*, *>,
    private val bulkhead: Bulkhead,
    private val registry: MeterRegistry,
    private val classify: (Throwable) -> IntegrationException,
) {
    private val breaker = breakers.create(name)

    /** Runs [action] once under the guards, or throws what [classifyWith] makes of its failure. */
    fun <T : Any> call(
        classifyWith: (Throwable) -> IntegrationException = classify,
        action: () -> T,
    ): T {
        val sample = Timer.start(registry)
        var outcome = SUCCESS
        try {
            return breaker.run(
                { attempt(classifyWith, action) },
                { cause -> refuse(checkNotNull(cause), classifyWith) },
            )
        } catch (ex: IntegrationException) {
            outcome = ex.kind.name.lowercase()
            throw ex
        } finally {
            sample.stop(registry.timer(METER, "integration", name, "outcome", outcome))
        }
    }

    /**
     * The bulkhead sits around the action itself, inside the time limit, so a call that outlives
     * its limit keeps its place until it really ends. The action's failure is classified here
     * because the breaker decides by the kind whether to count it; a full bulkhead is not, and
     * `ignore-exceptions` keeps it from counting.
     */
    private fun <T : Any> attempt(
        classifyWith: (Throwable) -> IntegrationException,
        action: () -> T,
    ): T =
        bulkhead.executeSupplier {
            runCatching(action).getOrElse { refuse(it, classifyWith) }
        }

    private fun refuse(
        failure: Throwable,
        classifyWith: (Throwable) -> IntegrationException,
    ): Nothing = throw failure as? IntegrationException ?: classifyWith(failure)

    private companion object {
        const val METER = "finaxis.integration.calls"
        const val SUCCESS = "success"
    }
}

/**
 * Tells a circuit breaker which failures count towards opening it: those that say the service is
 * struggling, never one user's rejected request. Named in `application.yaml` as each instance's
 * `record-failure-predicate`; anything that is not an [IntegrationException], such as an expired
 * time limit, counts.
 */
class OpensCircuitPredicate : Predicate<Throwable> {
    override fun test(failure: Throwable): Boolean = failure.failureKind.opensCircuit
}
