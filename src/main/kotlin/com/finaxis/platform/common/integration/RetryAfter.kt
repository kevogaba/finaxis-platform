package com.finaxis.platform.common.integration

import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** How long a service's `Retry-After` [header] asks to wait: seconds or an HTTP date. */
fun retryAfter(header: String?): Duration? {
    val value = header?.trim() ?: return null
    val wait =
        value.toLongOrNull()?.let(Duration::ofSeconds)
            ?: runCatching {
                Duration.between(
                    Instant.now(),
                    ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME),
                )
            }.getOrNull()
    return wait?.takeUnless(Duration::isNegative)
}
