package com.finaxis.platform.notifications

import java.time.LocalDate
import java.util.UUID

/** Notifications-owned port for a tenant's business date, implemented by `lifecycle`. */
fun interface NotificationBusinessDateLookup {
    /** The tenant's current business date, or null when it has none. */
    fun currentBusinessDate(organisationId: UUID): LocalDate?
}
