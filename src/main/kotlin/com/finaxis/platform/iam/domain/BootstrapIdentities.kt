package com.finaxis.platform.iam.domain

import java.util.UUID

/** The two seeded bootstrap users (`V3`, `V4`), named by `user_account.id` and never by email. */
object BootstrapIdentities {
    /** Each seeded user id with its handle, `local.admin` and `local.checker`. */
    val HANDLES: Map<UUID, String> =
        mapOf(
            UUID.fromString("11111111-1111-1111-1111-111111111111") to "local.admin",
            UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddd01") to "local.checker",
        )

    /** The seeded bootstrap user ids. */
    val USER_IDS: Set<UUID> = HANDLES.keys
}
