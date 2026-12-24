package com.finaxis.platform.lifecycle.adapter.outbound.notification

import com.finaxis.platform.lifecycle.application.BusinessDateStore
import com.finaxis.platform.notifications.NotificationBusinessDateLookup
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** Answers the notifications module's question about a tenant's business date. */
@Component
class LifecycleNotificationLookupAdapter(
    private val businessDates: BusinessDateStore,
) : NotificationBusinessDateLookup {
    override fun currentBusinessDate(organisationId: UUID): LocalDate? =
        businessDates.current(organisationId)?.currentBusinessDate
}
