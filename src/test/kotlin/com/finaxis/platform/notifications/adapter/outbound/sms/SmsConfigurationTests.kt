package com.finaxis.platform.notifications.adapter.outbound.sms

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.integration.IntegrationFailureKind
import com.finaxis.platform.notifications.application.port.outbound.sms.SmsDeliveryException
import com.finaxis.platform.notifications.application.port.outbound.sms.SmsMessage
import com.finaxis.platform.snapshot
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.mock.env.MockEnvironment
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SmsConfigurationTests {
    private val registry = SimpleMeterRegistry()
    private val message = SmsMessage(uuidV7(), "+255700000001", "secret code 1234")

    @Test
    fun `NONE fails as misconfigured and is metered`() {
        val gateway = gateway(SmsProvider.NONE, MockEnvironment())

        val failure = assertFailsWith<SmsDeliveryException> { gateway.send(message) }

        assertEquals(IntegrationFailureKind.MISCONFIGURED, failure.kind)
        val timer = registry.find("finaxis.sms.delivery.duration").tags("outcome", "misconfigured")
        assertEquals(1L, timer.timer()?.count())
    }

    @Test
    fun `LOG logs the dispatch id and the length only`() {
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val logger = LoggerFactory.getLogger(LogSmsGateway::class.java) as Logger
        logger.addAppender(appender)
        try {
            gateway(SmsProvider.LOG, MockEnvironment()).send(message)
        } finally {
            logger.detachAppender(appender)
        }

        val line = appender.snapshot().single().formattedMessage
        assertEquals("SMS for dispatch ${message.dispatchId}: 16 characters.", line)
        assertTrue(message.phoneNumber !in message.toString())
        assertTrue(message.text !in message.toString())
    }

    @Test
    fun `LOG is refused in production`() {
        val production = MockEnvironment().apply { setActiveProfiles("production") }

        assertFailsWith<IllegalStateException> { gateway(SmsProvider.LOG, production) }
        gateway(SmsProvider.NONE, production)
    }

    private fun gateway(
        provider: SmsProvider,
        environment: MockEnvironment,
    ) = SmsConfiguration().smsGateway(SmsProperties(provider), environment, registry)
}
