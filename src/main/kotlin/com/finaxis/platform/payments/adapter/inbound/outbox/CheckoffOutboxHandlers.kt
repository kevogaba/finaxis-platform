package com.finaxis.platform.payments.adapter.inbound.outbox

import com.finaxis.platform.common.jobs.deterministicJobId
import com.finaxis.platform.common.transitions.OutboxHandlerHints
import com.finaxis.platform.payments.adapter.inbound.jobrunr.BuildCheckoffScheduleJobRequest
import com.finaxis.platform.payments.domain.CheckoffScheduleRequested
import io.namastack.outbox.annotation.OutboxHandler
import org.jobrunr.scheduling.JobRequestScheduler
import org.springframework.context.annotation.ImportRuntimeHints
import org.springframework.stereotype.Component

/** What happens after a deduction schedule is asked for. */
@Component
@ImportRuntimeHints(CheckoffOutboxHints::class)
class CheckoffOutboxHandlers(
    private val jobs: JobRequestScheduler,
) {
    /** Queues the building: one job for each request. */
    @OutboxHandler(id = "payments.build-checkoff-schedule")
    fun build(event: CheckoffScheduleRequested) {
        jobs.enqueue(
            deterministicJobId("checkoff-schedule:${event.checkoffCycleId}:${event.run}"),
            BuildCheckoffScheduleJobRequest(event.organisationId, event.checkoffCycleId, event.run),
        )
    }
}

/** The native image's metadata for [CheckoffOutboxHandlers] and the event they take. */
class CheckoffOutboxHints : OutboxHandlerHints(CheckoffOutboxHandlers::class.java)
