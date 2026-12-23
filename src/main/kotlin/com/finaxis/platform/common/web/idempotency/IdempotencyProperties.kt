package com.finaxis.platform.common.web.idempotency

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/** Typed retention, recovery, cleanup, and safe-header settings for mutation idempotency. */
@ConfigurationProperties(prefix = "finaxis.api.idempotency")
data class IdempotencyProperties(
    val retention: Duration = Duration.ofHours(DEFAULT_RETENTION_HOURS),
    val inProgressTimeout: Duration = Duration.ofMinutes(DEFAULT_IN_PROGRESS_TIMEOUT_MINUTES),
    val cleanupSchedule: String = "0 */15 * * * *",
    val cleanupBatchSize: Int = 500,
    val maxRequestBodyBytes: Int = DEFAULT_MAX_REQUEST_BODY_BYTES,
    val maxResponseBodyBytes: Int = DEFAULT_MAX_RESPONSE_BODY_BYTES,
    val safeDomainHeaders: Set<String> = setOf("X-Domain-Reference"),
) {
    init {
        require(!retention.isNegative && !retention.isZero) { "Retention must be positive" }
        require(!inProgressTimeout.isNegative && !inProgressTimeout.isZero) {
            "In-progress timeout must be positive"
        }
        require(retention > inProgressTimeout) {
            "Retention must outlast the in-progress timeout"
        }
        require(cleanupSchedule.isNotBlank()) { "Cleanup schedule must not be blank" }
        require(cleanupBatchSize > 0) { "Cleanup batch size must be positive" }
        require(maxRequestBodyBytes > 0) { "Maximum request body size must be positive" }
        require(maxRequestBodyBytes <= MAXIMUM_REQUEST_BODY_BYTES) {
            "Maximum request body size must not exceed $MAXIMUM_REQUEST_BODY_BYTES bytes"
        }
        require(maxResponseBodyBytes > 0) { "Maximum replay response body size must be positive" }
        require(safeDomainHeaders.all { it.startsWith("X-Domain-") }) {
            "Safe domain response headers must use the X-Domain- prefix"
        }
    }

    /** Shared bounds of request bodies. */
    companion object {
        /** The most any route may buffer, the raw routes included. */
        const val MAXIMUM_REQUEST_BODY_BYTES: Int = 10_485_760

        private const val DEFAULT_RETENTION_HOURS: Long = 24
        private const val DEFAULT_IN_PROGRESS_TIMEOUT_MINUTES: Long = 5
        private const val DEFAULT_MAX_REQUEST_BODY_BYTES: Int = 1_048_576
        private const val DEFAULT_MAX_RESPONSE_BODY_BYTES: Int = 1_048_576
    }
}
