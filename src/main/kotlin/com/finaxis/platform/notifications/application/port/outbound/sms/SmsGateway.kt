package com.finaxis.platform.notifications.application.port.outbound.sms

import com.finaxis.platform.common.integration.IntegrationException
import com.finaxis.platform.common.integration.IntegrationFailureKind
import java.util.UUID

/** One text message. The number and the text are never stored or logged. */
data class SmsMessage(
    val dispatchId: UUID,
    val phoneNumber: String,
    val text: String,
) {
    override fun toString(): String = "SmsMessage(dispatchId=$dispatchId, [redacted])"
}

/** Confirms a message was accepted, with the provider's reference when it gives one. */
data class SmsReceipt(
    val providerReference: String?,
)

/** A failed attempt to send a text message. */
class SmsDeliveryException(
    kind: IntegrationFailureKind,
    message: String,
    cause: Throwable? = null,
) : IntegrationException(kind, message, cause)

/** Sends text messages; each market's provider adapter implements it. Called from jobs only. */
fun interface SmsGateway {
    /**
     * @throws SmsDeliveryException for every failure; its kind says whether a retry can help
     */
    fun send(message: SmsMessage): SmsReceipt
}
