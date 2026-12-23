package com.finaxis.platform.notifications.adapter.inbound.outbox

import com.finaxis.platform.common.jobs.deterministicJobId
import com.finaxis.platform.common.transitions.OutboxHandlerHints
import com.finaxis.platform.notifications.domain.MemberMessageRequested
import io.namastack.outbox.annotation.OutboxHandler
import org.jobrunr.scheduling.JobRequestScheduler
import org.springframework.context.annotation.ImportRuntimeHints
import org.springframework.stereotype.Component

/** Queues one job for each requested message; a repeated delivery queues nothing new. */
@Component
@ImportRuntimeHints(NotificationOutboxHints::class)
class NotificationOutboxHandlers(
    private val jobs: JobRequestScheduler,
) {
    /** The id is stored in each outbox record, so it never changes. */
    @OutboxHandler(id = "notifications.send-member-message")
    fun sendMemberMessage(event: MemberMessageRequested) {
        jobs.enqueue(
            deterministicJobId("notification-dispatch:${event.dispatchId}"),
            SendMemberMessageJobRequest(event.organisationId, event.dispatchId),
        )
    }
}

/** The native image's metadata for [NotificationOutboxHandlers] and the event they take. */
class NotificationOutboxHints : OutboxHandlerHints(NotificationOutboxHandlers::class.java)
