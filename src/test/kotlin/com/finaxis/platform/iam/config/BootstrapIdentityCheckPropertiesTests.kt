package com.finaxis.platform.iam.config

import com.finaxis.platform.iam.config.BootstrapIdentityCheckProperties.Mode
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Configuration
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `finaxis.security.bootstrap-identity-check` (#477): the base profile's `OFF`, the `production`
 * profile's `FAIL`, the environment override, the refusal of an unknown mode, and the class default
 * that fails closed when the YAML line is lost. The context shape mirrors
 * `DeploymentMarketsPropertiesTests`: the shared YAML files are loaded as files.
 */
class BootstrapIdentityCheckPropertiesTests {
    @Test
    fun `the class default fails closed`() {
        assertEquals(Mode.FAIL, BootstrapIdentityCheckProperties().bootstrapIdentityCheck)
    }

    @Test
    fun `the base profile is OFF`() {
        context(BASE_LOCATION).use { context ->
            val bound = context.getBean(BootstrapIdentityCheckProperties::class.java)
            assertEquals(Mode.OFF, bound.bootstrapIdentityCheck)
        }
    }

    @Test
    fun `the production profile is FAIL`() {
        context(PRODUCTION_LOCATIONS).use { context ->
            val bound = context.getBean(BootstrapIdentityCheckProperties::class.java)
            assertEquals(Mode.FAIL, bound.bootstrapIdentityCheck)
        }
    }

    @Test
    fun `the production profile takes the environment's WARN`() {
        context(
            PRODUCTION_LOCATIONS,
            "FINAXIS_SECURITY_BOOTSTRAP_IDENTITY_CHECK=WARN",
        ).use { context ->
            val bound = context.getBean(BootstrapIdentityCheckProperties::class.java)
            assertEquals(Mode.WARN, bound.bootstrapIdentityCheck)
        }
    }

    @Test
    fun `an unknown mode is refused and the failure names the property`() {
        val failure =
            assertThrows<Exception> {
                context(BASE_LOCATION, "finaxis.security.bootstrap-identity-check=MAYBE").use { }
            }

        val report = causesOf(failure).joinToString(" | ") { it.message.orEmpty() }
        assertTrue(
            "bootstrap-identity-check" in report || "bootstrapIdentityCheck" in report,
            "the failure names the property: $report",
        )
    }

    private fun causesOf(failure: Throwable): List<Throwable> =
        generateSequence(failure) { it.cause }.toList()

    private fun context(
        locations: String,
        vararg properties: String,
    ): ConfigurableApplicationContext =
        SpringApplicationBuilder(BootstrapIdentityTestApplication::class.java)
            .apply { if (locations == PRODUCTION_LOCATIONS) profiles("production") }
            .web(WebApplicationType.NONE)
            .run(
                "--spring.config.location=$locations",
                *properties.map { if (it.startsWith("--")) it else "--$it" }.toTypedArray(),
            )

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(BootstrapIdentityCheckProperties::class)
    private class BootstrapIdentityTestApplication

    private companion object {
        const val BASE_LOCATION = "optional:file:src/main/resources/application.yaml"
        const val PRODUCTION_LOCATIONS =
            "$BASE_LOCATION,optional:file:src/main/resources/application-production.yaml"
    }
}
