package com.finaxis.platform.config

import io.github.resilience4j.springboot.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import io.github.resilience4j.springboot.circuitbreaker.autoconfigure.CircuitBreakerRefreshScopedRegistryAutoConfiguration
import io.github.resilience4j.springboot.timelimiter.autoconfigure.TimeLimiterAutoConfiguration
import io.github.resilience4j.springboot.timelimiter.autoconfigure.TimeLimiterRefreshScopedRegistryAutoConfiguration
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.boot.test.context.assertj.AssertableApplicationContext
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.cloud.autoconfigure.RefreshAutoConfiguration
import org.springframework.cloud.circuitbreaker.resilience4j.Resilience4JAutoConfiguration
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.io.FileSystemResource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Spring AOT must be able to generate code for every bean definition: both container images (JVM
 * and native) run from AOT output, and `bootBuildImage` stops at `processAot` when it cannot.
 *
 * Spring Cloud 2026.0 (Resilience4j 2.4) broke that. Resilience4j's
 * `*RefreshScopedRegistryAutoConfiguration` classes are active whenever Spring Cloud's
 * `RefreshScope` bean exists; they put `@RefreshScope` on the circuit breaker and time limiter
 * registries, and AOT cannot generate code for a `RefreshScope`
 * (`UnsupportedTypeValueCodeGenerationException`). Every image build after the Spring Boot 4.2
 * upgrade failed there. The application loads no configuration at run time (no Spring Cloud
 * Config, no Bus) and exposes no refresh endpoint, so `spring.cloud.refresh.enabled: false`
 * removes the scope, and with it the refresh-scoped registries, at no cost.
 *
 * These tests build those auto-configurations with the real `application.yaml` and look for the
 * refresh scope, so the cause shows up in the unit suite. The end-to-end proof that AOT
 * processing succeeds is the `processAot` task that `bootBuildImage` runs.
 */
class SpringCloudRefreshScopeConfigurationTests {
    @Test
    fun `application yaml switches Spring Cloud's refresh scope and its health indicator off`() {
        val environment = applicationYaml()

        assertEquals("false", environment.getProperty("spring.cloud.refresh.enabled"))
        assertEquals("false", environment.getProperty("management.health.refresh.enabled"))
    }

    @Test
    fun `with the packaged configuration nothing is refresh scoped`() {
        contextRunner().run { context ->
            assertNull(context.startupFailure)
            assertFalse(context.containsBean("refreshScope"))
            assertTrue(context.refreshScopedBeanNames().isEmpty())
            assertTrue(context.containsBean("circuitBreakerRegistry"))
            assertTrue(context.containsBean("timeLimiterRegistry"))
        }
    }

    /**
     * Pins the upstream defect, so the day Spring Cloud or Resilience4j fixes it this test fails
     * and says the property can be reconsidered (the configuration inventory is re-checked on
     * every upgrade). It is not a requirement that the defect exists.
     */
    @Test
    fun `canary - with the refresh scope on both registries are refresh scoped`() {
        contextRunner("spring.cloud.refresh.enabled=true").run { context ->
            assertNull(context.startupFailure)
            assertTrue(context.containsBean("refreshScope"))
            assertEquals(
                setOf("scopedTarget.circuitBreakerRegistry", "scopedTarget.timeLimiterRegistry"),
                context.refreshScopedBeanNames().toSet(),
            )
        }
    }

    /**
     * What creates the registries in the application: Spring Cloud's scope, Resilience4j's
     * registries and the Spring Cloud circuit breaker factory, configured by `application.yaml`.
     * `overrides` win over it, as an environment variable would.
     */
    private fun contextRunner(vararg overrides: String): ApplicationContextRunner =
        ApplicationContextRunner()
            .withInitializer { it.environment.propertySources.addLast(applicationYamlSource()) }
            .withPropertyValues(*overrides)
            .withConfiguration(
                AutoConfigurations.of(
                    RefreshAutoConfiguration::class.java,
                    CircuitBreakerRefreshScopedRegistryAutoConfiguration::class.java,
                    CircuitBreakerAutoConfiguration::class.java,
                    TimeLimiterRefreshScopedRegistryAutoConfiguration::class.java,
                    TimeLimiterAutoConfiguration::class.java,
                    Resilience4JAutoConfiguration::class.java,
                ),
            )

    /** The beans whose definition is in Spring Cloud's `refresh` scope. */
    private fun AssertableApplicationContext.refreshScopedBeanNames(): List<String> {
        val beanFactory = sourceApplicationContext.beanFactory
        return beanFactory.beanDefinitionNames.filter {
            beanFactory.getBeanDefinition(it).scope == "refresh"
        }
    }

    private fun applicationYaml(): StandardEnvironment =
        StandardEnvironment().apply { propertySources.addLast(applicationYamlSource()) }

    private fun applicationYamlSource() =
        YamlPropertySourceLoader()
            .load("application", FileSystemResource("src/main/resources/application.yaml"))
            .first()
}
