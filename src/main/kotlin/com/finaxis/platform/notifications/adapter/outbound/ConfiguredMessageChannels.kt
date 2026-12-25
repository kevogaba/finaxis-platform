package com.finaxis.platform.notifications.adapter.outbound

import com.finaxis.platform.common.messaging.SmsAvailability
import com.finaxis.platform.notifications.adapter.outbound.email.EmailProperties
import com.finaxis.platform.notifications.adapter.outbound.sms.SmsProperties
import com.finaxis.platform.notifications.adapter.outbound.sms.SmsProvider
import com.finaxis.platform.notifications.application.dispatch.MessageChannels
import com.finaxis.platform.notifications.domain.NotificationChannel
import org.springframework.stereotype.Component

/** A channel is off with `finaxis.sms.provider=NONE` or `finaxis.email.enabled=false`. */
@Component
class ConfiguredMessageChannels(
    private val sms: SmsProperties,
    private val email: EmailProperties,
) : MessageChannels,
    SmsAvailability {
    override fun isSmsAvailable(): Boolean = isOn(NotificationChannel.SMS)

    override fun isOn(channel: NotificationChannel): Boolean =
        when (channel) {
            NotificationChannel.SMS -> sms.provider != SmsProvider.NONE
            NotificationChannel.EMAIL -> email.enabled
        }
}
