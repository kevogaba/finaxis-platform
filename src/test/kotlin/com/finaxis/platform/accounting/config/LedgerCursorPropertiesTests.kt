package com.finaxis.platform.accounting.config

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.context.properties.bind.validation.BindValidationException
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Configuration
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The key the general-ledger page cursor is sealed with comes from configuration and has no
 * secret default in production (BAL-04).
 *
 * The same shape `ProductionSecurityProfileTests` proves for the active-organisation secret: the
 * shared `application.yaml` carries a recognisably local value so development and the integration
 * suites boot, and `application-production.yaml` names the environment variable and nothing after
 * it, so a production deployment without one does not start at all rather than starting with a key
 * every clone of this repository knows.
 */
class LedgerCursorPropertiesTests {
    @Test
    fun `production starts with a supplied secret and uses it`() {
        context(PRODUCTION_LOCATIONS, "$SECRET_ENV=$STRONG_SECRET").use { context ->
            val properties = context.getBean(LedgerCursorProperties::class.java)
            assertEquals(STRONG_SECRET, properties.secret)
            assertEquals(LedgerCursorProperties.DEFAULT_TTL, properties.ttl)
        }
    }

    @Test
    fun `production fails fast without a secret rather than falling back to the local one`() {
        val failure = assertThrows<Exception> { context(PRODUCTION_LOCATIONS).use { } }

        val chain = causesOf(failure)
        assertTrue(
            chain.any { it.message.orEmpty().contains(SECRET_ENV) },
            "the failure names the variable to set: ${chain.map { it.message }}",
        )
    }

    @Test
    fun `production refuses a secret shorter than a full HMAC block`() {
        val failure =
            assertThrows<Exception> {
                context(PRODUCTION_LOCATIONS, "$SECRET_ENV=too-short").use { }
            }

        // The refusal must be the `@Size` violation on the secret, not some other failure of the
        // same context: a bare "it threw" passes for a missing driver or a typo in the location.
        val chain = causesOf(failure)
        assertTrue(
            chain.any { it is BindValidationException },
            "expected a binding validation failure: ${chain.map { it::class.simpleName }}",
        )
        val report = chain.joinToString(" | ") { it.message.orEmpty() }
        assertTrue(
            "finaxis.accounting.ledger-cursor" in report && "'secret'" in report &&
                "Size" in report && "$MINIMUM_SECRET_LENGTH" in report,
            "the violation must name the property and the length bound: $report",
        )
    }

    @Test
    fun `the shared profile carries a local development secret and a thirty minute lifetime`() {
        context(BASE_LOCATION).use { context ->
            val properties = context.getBean(LedgerCursorProperties::class.java)
            assertTrue(
                properties.secret.startsWith("local-development-change-me"),
                "recognisably a development value, never a production one",
            )
            assertEquals(Duration.ofMinutes(30), properties.ttl)
        }
    }

    @Test
    fun `a lifetime that is not positive is refused`() {
        assertThrows<IllegalArgumentException> {
            LedgerCursorProperties(secret = STRONG_SECRET, ttl = Duration.ZERO)
        }
    }

    private fun causesOf(failure: Throwable): List<Throwable> =
        generateSequence(failure) { it.cause }.toList()

    private fun context(
        locations: String,
        vararg properties: String,
    ): ConfigurableApplicationContext =
        SpringApplicationBuilder(LedgerCursorTestApplication::class.java)
            .apply { if (locations == PRODUCTION_LOCATIONS) profiles("production") }
            .web(WebApplicationType.NONE)
            .run(
                "--spring.config.location=$locations",
                *properties.map { "--$it" }.toTypedArray(),
            )

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(LedgerCursorProperties::class)
    private class LedgerCursorTestApplication

    private companion object {
        const val MINIMUM_SECRET_LENGTH = LedgerCursorProperties.MINIMUM_SECRET_LENGTH
        const val SECRET_ENV = "FINAXIS_ACCOUNTING_LEDGER_CURSOR_SECRET"
        const val STRONG_SECRET = "production-test-accounting-ledger-cursor-secret"
        const val BASE_LOCATION = "optional:file:src/main/resources/application.yaml"
        const val PRODUCTION_LOCATIONS =
            "$BASE_LOCATION,optional:file:src/main/resources/application-production.yaml"
    }
}
