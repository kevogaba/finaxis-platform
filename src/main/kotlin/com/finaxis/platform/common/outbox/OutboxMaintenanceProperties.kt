package com.finaxis.platform.common.outbox

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/** The upkeep of the outbox table, which Namastack has no property for. */
@ConfigurationProperties("finaxis.outbox")
data class OutboxMaintenanceProperties(
    /** How long a completed record is kept (`FINAXIS_OUTBOX_COMPLETED_RETENTION`). */
    val completedRetention: Duration = Duration.ofDays(DEFAULT_RETENTION_DAYS),
) {
    init {
        require(!completedRetention.isNegative) {
            "finaxis.outbox.completed-retention must not be negative."
        }
    }

    private companion object {
        const val DEFAULT_RETENTION_DAYS = 7L
    }
}
