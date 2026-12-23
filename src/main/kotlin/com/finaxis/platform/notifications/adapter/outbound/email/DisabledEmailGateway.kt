package com.finaxis.platform.notifications.adapter.outbound.email

import com.finaxis.platform.common.integration.IntegrationFailureKind
import com.finaxis.platform.notifications.application.port.outbound.email.EmailDeliveryException
import com.finaxis.platform.notifications.application.port.outbound.email.EmailDeliveryReceipt
import com.finaxis.platform.notifications.application.port.outbound.email.EmailGateway
import com.finaxis.platform.notifications.application.port.outbound.email.EmailMessage

/**
 * Active when `finaxis.email.enabled=false`. It fails as `MISCONFIGURED`, so an email asked for
 * while delivery is off is kept and sent if delivery is switched on before its retries end.
 */
class DisabledEmailGateway : EmailGateway {
    override fun send(message: EmailMessage): EmailDeliveryReceipt =
        throw EmailDeliveryException(
            IntegrationFailureKind.MISCONFIGURED,
            "Email delivery is disabled.",
        )
}
