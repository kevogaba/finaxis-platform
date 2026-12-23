package com.finaxis.platform.notifications.domain

import com.finaxis.platform.common.transitions.OutboxEvent
import java.util.UUID

/** One message on one channel is waiting to be sent. */
data class MemberMessageRequested(
    val organisationId: UUID,
    val dispatchId: UUID,
) : OutboxEvent
