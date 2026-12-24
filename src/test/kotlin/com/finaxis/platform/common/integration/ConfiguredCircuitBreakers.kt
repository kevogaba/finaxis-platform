package com.finaxis.platform.common.integration

import io.github.resilience4j.bulkhead.BulkheadRegistry
import io.github.resilience4j.springboot.bulkhead.autoconfigure.BulkheadAutoConfiguration
import io.github.resilience4j.springboot.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import io.github.resilience4j.springboot.timelimiter.autoconfigure.TimeLimiterAutoConfiguration
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.cloud.circuitbreaker.resilience4j.Resilience4JAutoConfiguration
import org.springframework.cloud.client.circuitbreaker.CircuitBreakerFactory
import org.springframework.core.io.FileSystemResource

/** Runs [test] with the circuit breakers, bulkheads and time limits of `application.yaml`. */
fun withConfiguredCircuitBreakers(
    vararg overrides: String,
    test: (CircuitBreakerFactory<*, *>, BulkheadRegistry) -> Unit,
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
                BulkheadAutoConfiguration::class.java,
                CircuitBreakerAutoConfiguration::class.java,
                TimeLimiterAutoConfiguration::class.java,
                Resilience4JAutoConfiguration::class.java,
            ),
        ).run {
            test(
                it.getBean(CircuitBreakerFactory::class.java),
                it.getBean(BulkheadRegistry::class.java),
            )
        }
}
