package com.finaxis.platform.notifications.adapter.outbound

import com.finaxis.platform.notifications.adapter.outbound.email.EmailProperties
import com.finaxis.platform.notifications.adapter.outbound.sms.SmsProperties
import com.finaxis.platform.notifications.adapter.outbound.sms.SmsProvider
import com.finaxis.platform.notifications.domain.NotificationChannel
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConfiguredMessageChannelsTests {
    @Test
    fun `NONE switches SMS off and disabled email switches email off`() {
        val off =
            ConfiguredMessageChannels(
                SmsProperties(SmsProvider.NONE),
                EmailProperties(enabled = false),
            )
        val on =
            ConfiguredMessageChannels(
                SmsProperties(SmsProvider.LOG),
                EmailProperties(enabled = true),
            )

        NotificationChannel.entries.forEach {
            assertFalse(off.isOn(it))
            assertTrue(on.isOn(it))
        }
    }
}
