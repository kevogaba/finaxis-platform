package com.finaxis.platform.notifications.adapter.outbound.sms

import com.finaxis.platform.common.integration.IntegrationFailureKind
import com.finaxis.platform.notifications.application.port.outbound.sms.SmsDeliveryException
import com.finaxis.platform.notifications.application.port.outbound.sms.SmsGateway
import com.finaxis.platform.notifications.application.port.outbound.sms.SmsMessage
import com.finaxis.platform.notifications.application.port.outbound.sms.SmsReceipt
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import org.slf4j.LoggerFactory

/** For local use: nothing is sent, and only the dispatch id and the text's length are logged. */
class LogSmsGateway : SmsGateway {
    override fun send(message: SmsMessage): SmsReceipt {
        log.info("SMS for dispatch {}: {} characters.", message.dispatchId, message.text.length)
        return SmsReceipt(providerReference = null)
    }

    private companion object {
        private val log = LoggerFactory.getLogger(LogSmsGateway::class.java)
    }
}

/**
 * `finaxis.sms.provider=NONE`. Member messages are skipped before they reach it; any other caller
 * gets `MISCONFIGURED`.
 */
class DisabledSmsGateway : SmsGateway {
    override fun send(message: SmsMessage): SmsReceipt =
        throw SmsDeliveryException(IntegrationFailureKind.MISCONFIGURED, "SMS is not configured.")
}

/** Times each attempt, tagged with success or the failure's kind only. */
class MeteredSmsGateway(
    private val delegate: SmsGateway,
    private val meterRegistry: MeterRegistry,
) : SmsGateway {
    override fun send(message: SmsMessage): SmsReceipt {
        val sample = Timer.start(meterRegistry)
        var outcome = "success"
        try {
            return delegate.send(message)
        } catch (ex: SmsDeliveryException) {
            outcome = ex.kind.name.lowercase()
            throw ex
        } finally {
            sample.stop(meterRegistry.timer("finaxis.sms.delivery.duration", "outcome", outcome))
        }
    }
}
