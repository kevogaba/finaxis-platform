package com.finaxis.platform.config

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * `finaxis.database.*`: what [DatabaseApplicationRoleCheck] does when the application's pool is
 * connected as a role that can modify the ledger.
 */
@ConfigurationProperties(prefix = "finaxis.database")
data class DatabaseApplicationRoleProperties(
    /** `FAIL` (the default) stops the start, `WARN` logs and starts, `OFF` skips the check. */
    val applicationRoleCheck: Mode = Mode.FAIL,
) {
    /** The check's three outcomes. */
    enum class Mode {
        /** Refuse to start. */
        FAIL,

        /** Log one `ERROR` and start. */
        WARN,

        /** Do not check. */
        OFF,
    }
}
