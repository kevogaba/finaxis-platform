package com.finaxis.platform.notifications.adapter.outbound.sms

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Configuration

/** `production` states how text messages leave: there is no default (#536). */
class SmsPropertiesProductionTests {
    @Test
    fun `production starts with NONE`() {
        context("--FINAXIS_SMS_PROVIDER=NONE").use {
            assertThat(it.getBean(SmsProperties::class.java).provider).isEqualTo(SmsProvider.NONE)
        }
    }

    @Test
    fun `production refuses to start without the setting`() {
        assertThrows<Exception> { context().use { } }
    }

    @Test
    fun `production refuses to start with a blank setting`() {
        assertThrows<Exception> { context("--FINAXIS_SMS_PROVIDER=").use { } }
    }

    private fun context(vararg arguments: String): ConfigurableApplicationContext =
        SpringApplicationBuilder(Application::class.java)
            .profiles("production")
            .web(WebApplicationType.NONE)
            .run(
                "--spring.config.location=optional:file:src/main/resources/application.yaml," +
                    "optional:file:src/main/resources/application-production.yaml",
                *arguments,
            )

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(SmsProperties::class)
    private class Application
}
