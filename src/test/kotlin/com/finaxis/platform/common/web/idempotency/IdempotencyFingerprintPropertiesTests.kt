package com.finaxis.platform.common.web.idempotency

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

/** The fingerprint key comes from configuration and has no default in production. */
class IdempotencyFingerprintPropertiesTests {
    @Test
    fun `production starts with a supplied secret and uses it`() {
        context(PRODUCTION_LOCATIONS, "$SECRET_ENV=$STRONG_SECRET").use { context ->
            val properties = context.getBean(IdempotencyFingerprintProperties::class.java)

            assertEquals(STRONG_SECRET, properties.fingerprintSecret)
        }
    }

    @Test
    fun `production fails fast without a secret and names the variable`() {
        val report = report(assertThrows<Exception> { context(PRODUCTION_LOCATIONS).use { } })

        assertTrue(SECRET_ENV in report, report)
    }

    @Test
    fun `a short secret is refused without being printed`() {
        val report =
            report(
                assertThrows<Exception> {
                    context(PRODUCTION_LOCATIONS, "$SECRET_ENV=$SHORT_SECRET").use { }
                },
            )

        assertTrue(SECRET_ENV in report, report)
        assertFalse(SHORT_SECRET in report, "the refusal must not carry the value")
    }

    @Test
    fun `the shared profile carries a local development secret`() {
        context(BASE_LOCATION).use { context ->
            val properties = context.getBean(IdempotencyFingerprintProperties::class.java)

            assertTrue(properties.fingerprintSecret.startsWith("local-development-change-me"))
        }
    }

    private fun report(failure: Throwable): String =
        generateSequence(failure) { it.cause }.joinToString(" | ") { it.message.orEmpty() }

    private fun context(
        locations: String,
        vararg properties: String,
    ): ConfigurableApplicationContext =
        SpringApplicationBuilder(FingerprintTestApplication::class.java)
            .apply { if (locations == PRODUCTION_LOCATIONS) profiles("production") }
            .web(WebApplicationType.NONE)
            .run(
                "--spring.config.location=$locations",
                *properties.map { "--$it" }.toTypedArray(),
            )

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(IdempotencyFingerprintProperties::class)
    private class FingerprintTestApplication

    private companion object {
        const val SECRET_ENV = "FINAXIS_API_IDEMPOTENCY_FINGERPRINT_SECRET"
        const val STRONG_SECRET = "production-test-idempotency-fingerprint-secret"
        const val SHORT_SECRET = "too-short-value"
        const val BASE_LOCATION = "optional:file:src/main/resources/application.yaml"
        const val PRODUCTION_LOCATIONS =
            "$BASE_LOCATION,optional:file:src/main/resources/application-production.yaml"
    }
}
