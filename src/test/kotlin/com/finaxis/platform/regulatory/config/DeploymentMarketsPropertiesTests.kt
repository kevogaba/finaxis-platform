package com.finaxis.platform.regulatory.config

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Configuration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `finaxis.deployment.markets` (#512, ADR 0060 D8): the validation a wrong value meets at bind
 * time, the local default, and the `production` profile's refusal to start without a value. The
 * context shape mirrors `DataKeyPropertiesTests`: the shared `application.yaml` is loaded as a
 * file, and the production document is added for the production case.
 */
class DeploymentMarketsPropertiesTests {
    @Test
    fun `an empty list of markets is refused`() {
        val failure =
            assertThrows<IllegalArgumentException> { DeploymentMarketsProperties(emptyList()) }

        assertTrue("must name a market" in failure.message.orEmpty())
    }

    @Test
    fun `a lower-case market code is refused`() {
        val failure =
            assertThrows<IllegalArgumentException> { DeploymentMarketsProperties(listOf("ke")) }

        assertTrue("two upper-case letters" in failure.message.orEmpty())
    }

    @Test
    fun `a three-letter market code is refused`() {
        assertThrows<IllegalArgumentException> { DeploymentMarketsProperties(listOf("KEN")) }
    }

    @Test
    fun `a blank market element is refused`() {
        val failure =
            assertThrows<IllegalArgumentException> { DeploymentMarketsProperties(listOf("")) }

        assertTrue("two upper-case letters" in failure.message.orEmpty())
    }

    @Test
    fun `a market listed twice is refused`() {
        val failure =
            assertThrows<IllegalArgumentException> {
                DeploymentMarketsProperties(listOf("KE", "TZ", "KE"))
            }

        assertTrue("lists a market twice" in failure.message.orEmpty())
    }

    @Test
    fun `a list serves its own markets and no other`() {
        val markets = DeploymentMarketsProperties(listOf("KE", "TZ"))

        assertTrue(markets.serves("KE"))
        assertTrue(markets.serves("TZ"))
        assertFalse(markets.serves("UG"))
        assertFalse(markets.serves("ke"), "a code is matched exactly, never folded")
    }

    @Test
    fun `the shared profile serves Kenya and Tanzania by default`() {
        context(BASE_LOCATION).use { context ->
            val properties = context.getBean(DeploymentMarketsProperties::class.java)
            assertEquals(listOf("KE", "TZ"), properties.markets)
        }
    }

    @Test
    fun `production without a markets value does not start and names the property`() {
        val failure = assertThrows<Exception> { context(PRODUCTION_LOCATIONS).use { } }

        val report = causesOf(failure).joinToString(" | ") { it.message.orEmpty() }
        assertTrue(
            "finaxis.deployment" in report,
            "the failure names the property to set: $report",
        )
    }

    @Test
    fun `production starts when the markets are supplied`() {
        context(PRODUCTION_LOCATIONS, "finaxis.deployment.markets=KE").use { context ->
            val properties = context.getBean(DeploymentMarketsProperties::class.java)
            assertEquals(listOf("KE"), properties.markets)
        }
    }

    @Test
    fun `the checks default to FAIL for the market and WARN for the binding`() {
        val properties = DeploymentMarketsProperties(listOf("KE"))
        assertEquals(DeploymentCheckMode.FAIL, properties.marketCheck)
        assertEquals(DeploymentCheckMode.WARN, properties.bindingCheck)

        context(BASE_LOCATION).use { context ->
            val bound = context.getBean(DeploymentMarketsProperties::class.java)
            assertEquals(DeploymentCheckMode.FAIL, bound.marketCheck)
            assertEquals(DeploymentCheckMode.WARN, bound.bindingCheck)
        }
    }

    @Test
    fun `the environment overrides each check`() {
        context(
            BASE_LOCATION,
            "finaxis.deployment.market-check=WARN",
            "finaxis.deployment.binding-check=FAIL",
        ).use { context ->
            val bound = context.getBean(DeploymentMarketsProperties::class.java)
            assertEquals(DeploymentCheckMode.WARN, bound.marketCheck)
            assertEquals(DeploymentCheckMode.FAIL, bound.bindingCheck)
        }
    }

    @Test
    fun `each check binds from its environment placeholder in application yaml`() {
        // application.yaml reads the two placeholders (FINAXIS_DEPLOYMENT_MARKET_CHECK and
        // FINAXIS_DEPLOYMENT_BINDING_CHECK). A command-line argument of a placeholder's name
        // resolves it exactly as an environment variable would, so the placeholder is under test.
        context(
            BASE_LOCATION,
            "FINAXIS_DEPLOYMENT_MARKET_CHECK=OFF",
            "FINAXIS_DEPLOYMENT_BINDING_CHECK=FAIL",
        ).use { context ->
            val bound = context.getBean(DeploymentMarketsProperties::class.java)
            assertEquals(DeploymentCheckMode.OFF, bound.marketCheck)
            assertEquals(DeploymentCheckMode.FAIL, bound.bindingCheck)
        }
    }

    @Test
    fun `an unknown check mode is refused`() {
        val failure =
            assertThrows<Exception> {
                context(BASE_LOCATION, "finaxis.deployment.market-check=MAYBE").use { }
            }

        val report = causesOf(failure).joinToString(" | ") { it.message.orEmpty() }
        assertTrue(
            "market-check" in report || "marketCheck" in report,
            "the failure names the property: $report",
        )
    }

    private fun causesOf(failure: Throwable): List<Throwable> =
        generateSequence(failure) { it.cause }.toList()

    private fun context(
        locations: String,
        vararg properties: String,
    ): ConfigurableApplicationContext =
        SpringApplicationBuilder(DeploymentMarketsTestApplication::class.java)
            .apply { if (locations == PRODUCTION_LOCATIONS) profiles("production") }
            .web(WebApplicationType.NONE)
            .run(
                "--spring.config.location=$locations",
                *properties.map { "--$it" }.toTypedArray(),
            )

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(DeploymentMarketsProperties::class)
    private class DeploymentMarketsTestApplication

    private companion object {
        const val BASE_LOCATION = "optional:file:src/main/resources/application.yaml"
        const val PRODUCTION_LOCATIONS =
            "$BASE_LOCATION,optional:file:src/main/resources/application-production.yaml"
    }
}
