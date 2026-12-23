package com.finaxis.platform.common.integration

import org.springframework.cloud.client.circuitbreaker.CircuitBreaker
import org.springframework.cloud.client.circuitbreaker.CircuitBreakerFactory
import org.springframework.cloud.client.circuitbreaker.ConfigBuilder
import java.util.function.Consumer
import java.util.function.Function
import java.util.function.Supplier

/** Circuit breakers that never open: a failure goes to the fallback, as a real one sends it. */
class ImmediateCircuitBreakers : CircuitBreakerFactory<Any, ConfigBuilder<Any>>() {
    /** The names asked for, in order. */
    val createdIds = mutableListOf<String>()

    override fun create(id: String): CircuitBreaker {
        createdIds += id
        return ImmediateCircuitBreaker
    }

    override fun configBuilder(id: String): ConfigBuilder<Any> = ConfigBuilder { Any() }

    override fun configureDefault(defaultConfiguration: Function<String, Any>) = Unit

    override fun configure(
        configure: Consumer<ConfigBuilder<Any>>,
        vararg ids: String,
    ) = Unit
}

private object ImmediateCircuitBreaker : CircuitBreaker {
    @Suppress("TooGenericExceptionCaught") // a circuit breaker sends every failure to the fallback
    override fun <T : Any> run(
        toRun: Supplier<T>,
        fallback: Function<Throwable?, T>,
    ): T =
        try {
            toRun.get()
        } catch (ex: Throwable) {
            fallback.apply(ex)
        }
}
