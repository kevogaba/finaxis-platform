package com.finaxis.platform.common.datakeys

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Configuration
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The deployment key-encryption key (KEK) comes from configuration and has no default in the
 * `production` profile (#505, ADR 0060 D11). The shape mirrors `LedgerCursorPropertiesTests`: the
 * shared `application.yaml` carries a recognisably local key so development boots, and
 * `application-production.yaml` names the environment variable and nothing after it.
 */
class DataKeyPropertiesTests {
    @Test
    fun `production starts with a supplied key encryption key`() {
        context(PRODUCTION_LOCATIONS, "$KEK_ID_ENV=prod1", "$KEK_ENV=$STRONG_KEK").use { context ->
            val kek = context.getBean(DataKeyProperties::class.java).kek
            assertEquals("prod1", kek.currentId)
            assertEquals(STRONG_KEK, kek.currentKey)
        }
    }

    @Test
    fun `production fails fast without a key encryption key, not the local one`() {
        val failure =
            assertThrows<Exception> {
                context(PRODUCTION_LOCATIONS, "$KEK_ID_ENV=prod1").use { }
            }

        val chain = causesOf(failure)
        assertTrue(
            chain.any { it.message.orEmpty().contains(KEK_ENV) },
            "the failure names the variable to set: ${chain.map { it.message }}",
        )
    }

    @Test
    fun `a key that is not thirty two bytes of base64 is refused`() {
        val failure =
            assertThrows<Exception> {
                context(BASE_LOCATION, "$KEK_ENV=${encode(ByteArray(16) { 1 })}").use { }
            }

        val report = causesOf(failure).joinToString(" | ") { it.message.orEmpty() }
        assertTrue(
            "finaxis.security.data-keys" in report && "32 bytes" in report,
            "the refusal names the property and the length: $report",
        )
    }

    @Test
    fun `a retired key may not reuse the current id`() {
        val failure =
            assertThrows<Exception> {
                context(
                    BASE_LOCATION,
                    "$KEK_ID_ENV=prod1",
                    "$KEK_ENV=$STRONG_KEK",
                    "finaxis.security.data-keys.kek.retired.prod1=$OLD_KEK",
                ).use { }
            }

        assertTrue(
            causesOf(failure).any {
                "a retired id may not be the current id" in it.message.orEmpty()
            },
            "the refusal names the rule",
        )
    }

    @Test
    fun `a retired id equal to the current id is refused when built in code`() {
        val failure =
            assertThrows<IllegalArgumentException> {
                DataKeyProperties.Kek(
                    currentId = "prod1",
                    currentKey = STRONG_KEK,
                    retired = mapOf("prod1" to OLD_KEK),
                )
            }

        assertTrue("a retired id may not be the current id" in failure.message.orEmpty())
    }

    @Test
    fun `a key of thirty three bytes is refused without echoing it`() {
        val bad = encode(ByteArray(33) { 4 })

        val failure = assertThrows<Exception> { context(BASE_LOCATION, "$KEK_ENV=$bad").use { } }

        val report = causesOf(failure).joinToString(" | ") { it.message.orEmpty() }
        assertTrue("32 bytes" in report, "the refusal names the length: $report")
        assertFalse(bad in report, "the refusal does not repeat the key")
    }

    @Test
    fun `a value that is not base64 is refused without echoing it`() {
        val bad = "not*base64!value"

        val failure = assertThrows<Exception> { context(BASE_LOCATION, "$KEK_ENV=$bad").use { } }

        val report = causesOf(failure).joinToString(" | ") { it.message.orEmpty() }
        assertTrue("32 bytes" in report, "the refusal names the length: $report")
        assertFalse(bad in report, "the refusal does not repeat the value")
    }

    @Test
    fun `an unterminated placeholder is refused by field name only`() {
        val failure =
            assertThrows<IllegalArgumentException> {
                DataKeyProperties.Kek(currentId = "kek1", currentKey = "\${X:abc")
            }

        assertTrue("currentKey" in failure.message.orEmpty())
        assertFalse("X:abc" in failure.message.orEmpty(), "the default is not echoed")
    }

    @Test
    fun `production without a key id is refused and names the variable`() {
        val failure =
            assertThrows<Exception> {
                context(PRODUCTION_LOCATIONS, "$KEK_ENV=$STRONG_KEK").use { }
            }

        assertTrue(
            causesOf(failure).any { KEK_ID_ENV in it.message.orEmpty() },
            "the failure names the id variable to set",
        )
    }

    @Test
    fun `production refuses a key id that is not lower case`() {
        val failure =
            assertThrows<Exception> {
                context(PRODUCTION_LOCATIONS, "$KEK_ID_ENV=PROD1", "$KEK_ENV=$STRONG_KEK").use { }
            }

        assertTrue(
            causesOf(failure).any { "lower-case" in it.message.orEmpty() },
            "the failure names the id rule",
        )
    }

    @Test
    fun `a blank maintenance schedule is refused`() {
        val failure =
            assertThrows<Exception> {
                context(BASE_LOCATION, "finaxis.security.data-keys.maintenance.schedule=").use { }
            }

        assertTrue(
            causesOf(failure).any { "schedule" in it.message.orEmpty() },
            "the failure names the schedule",
        )
    }

    @Test
    fun `the shared profile carries a local key encryption key and the batch bounds`() {
        context(BASE_LOCATION).use { context ->
            val properties = context.getBean(DataKeyProperties::class.java)
            assertEquals("local1", properties.kek.currentId)
            val decoded = Base64.getDecoder().decode(properties.kek.currentKey)
            assertTrue(
                String(decoded, Charsets.US_ASCII).startsWith("local-development-kek"),
                "recognisably a development value, never a production one",
            )
            assertEquals(200, properties.rekeyBatchSize)
            assertEquals(500, properties.rewrapBatchSize)
        }
    }

    @Test
    fun `toString never shows key material`() {
        val properties =
            DataKeyProperties(
                kek =
                    DataKeyProperties.Kek(
                        currentId = "prod1",
                        currentKey = STRONG_KEK,
                        retired = mapOf("old1" to OLD_KEK),
                    ),
            )

        val text = properties.toString()
        assertFalse(STRONG_KEK in text, "the current key is not shown")
        assertFalse(OLD_KEK in text, "the retired key is not shown")
        assertTrue("prod1" in text, "the current id is shown")
        assertTrue("old1" in text, "the retired id is shown")
    }

    private fun causesOf(failure: Throwable): List<Throwable> =
        generateSequence(failure) { it.cause }.toList()

    private fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun context(
        locations: String,
        vararg properties: String,
    ): ConfigurableApplicationContext =
        SpringApplicationBuilder(DataKeyTestApplication::class.java)
            .apply { if (locations == PRODUCTION_LOCATIONS) profiles("production") }
            .web(WebApplicationType.NONE)
            .run(
                "--spring.config.location=$locations",
                *properties.map { "--$it" }.toTypedArray(),
            )

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(DataKeyProperties::class)
    private class DataKeyTestApplication

    private companion object {
        const val KEK_ID_ENV = "FINAXIS_DATA_KEYS_KEK_ID"
        const val KEK_ENV = "FINAXIS_DATA_KEYS_KEK"
        val STRONG_KEK: String =
            Base64.getEncoder().encodeToString(ByteArray(32) { (it * 7).toByte() })
        val OLD_KEK: String =
            Base64.getEncoder().encodeToString(ByteArray(32) { (it * 3).toByte() })
        const val BASE_LOCATION = "optional:file:src/main/resources/application.yaml"
        const val PRODUCTION_LOCATIONS =
            "$BASE_LOCATION,optional:file:src/main/resources/application-production.yaml"
    }
}
