package com.finaxis.platform.notifications.adapter.outbound.sms

import com.finaxis.platform.notifications.application.port.outbound.sms.SmsGateway
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles

/** How text messages leave. A market's provider is added here with its adapter. */
enum class SmsProvider {
    /** Logs instead of sending; refused in `production`. */
    LOG,

    /** Sends nothing: SMS dispatches end `SKIPPED`. */
    NONE,
}

/** `finaxis.sms.provider`. `production` has no default for it. */
@ConfigurationProperties(prefix = "finaxis.sms")
data class SmsProperties(
    val provider: SmsProvider,
)

/**
 * The [SmsGateway] bean is registered unconditionally and chooses inside its body, so
 * `FINAXIS_SMS_PROVIDER` is read at container start and not frozen by Spring AOT (see
 * `EmailConfiguration`).
 */
@Configuration
@EnableConfigurationProperties(SmsProperties::class)
class SmsConfiguration {
    /** The configured gateway, metered. */
    @Bean
    fun smsGateway(
        properties: SmsProperties,
        environment: Environment,
        meterRegistry: MeterRegistry,
    ): SmsGateway {
        val delegate =
            when (properties.provider) {
                SmsProvider.LOG -> {
                    check(!environment.acceptsProfiles(Profiles.of("production"))) {
                        "finaxis.sms.provider=LOG is for local use; set NONE in production."
                    }
                    LogSmsGateway()
                }

                SmsProvider.NONE -> {
                    DisabledSmsGateway()
                }
            }
        return MeteredSmsGateway(delegate, meterRegistry)
    }
}
