package com.finaxis.platform.common.transitions

import org.junit.jupiter.api.Test
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.io.FileSystemResource
import org.springframework.modulith.events.EventExternalizationConfiguration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TransitionModuleConfigurationTests {
    @Test
    fun `only an outbox event is written to the outbox`() {
        ApplicationContextRunner()
            .withUserConfiguration(TransitionModuleConfiguration::class.java)
            .run { context ->
                val config = context.getBean(EventExternalizationConfiguration::class.java)

                assertTrue(config.supports(object : OutboxEvent {}))
                assertFalse(config.supports(object : TransitionEvent {}))
                assertFalse(config.serializeExternalization())
            }
    }

    @Test
    fun `application yaml configures Modulith externalization into the Namastack outbox`() {
        val environment = applicationYaml()

        assertEquals(
            "outbox",
            environment.getProperty("spring.modulith.events.externalization.mode"),
        )
        assertEquals(
            "false",
            environment.getProperty(
                "spring.modulith.events.externalization.serialize-externalization",
            ),
        )
        assertEquals("fixed", environment.getProperty("namastack.outbox.polling.trigger"))
        assertEquals("2s", environment.getProperty("namastack.outbox.polling.fixed.interval"))
        assertEquals("10", environment.getProperty("namastack.outbox.polling.batch-size"))
        assertEquals("5", environment.getProperty("namastack.outbox.retry.max-retries"))
        assertEquals("exponential", environment.getProperty("namastack.outbox.retry.policy"))
        assertEquals(
            "2s",
            environment.getProperty("namastack.outbox.retry.exponential.initial-delay"),
        )
        assertEquals(
            "5m",
            environment.getProperty("namastack.outbox.retry.exponential.max-delay"),
        )
        assertEquals(
            "2.0",
            environment.getProperty("namastack.outbox.retry.exponential.multiplier"),
        )
        assertEquals("500ms", environment.getProperty("namastack.outbox.retry.jitter"))
        assertEquals(
            "true",
            environment.getProperty("namastack.outbox.processing.stop-on-first-failure"),
        )
        assertEquals(
            "false",
            environment.getProperty("namastack.outbox.processing.delete-completed-records"),
        )
        val recordStatuses = "namastack.outbox.observability.metrics.record-statuses"
        assertEquals(
            listOf("new", "failed"),
            (0..2).mapNotNull { environment.getProperty("$recordStatuses[$it]") },
        )
    }

    /**
     * `application.yaml` in a real Environment, so its "${FINAXIS_...:default}" placeholders
     * resolve to their defaults (no matching OS variable is set in the test JVM).
     */
    private fun applicationYaml(): StandardEnvironment =
        StandardEnvironment().apply {
            propertySources.addFirst(
                YamlPropertySourceLoader()
                    .load("application", FileSystemResource("src/main/resources/application.yaml"))
                    .first(),
            )
        }
}
