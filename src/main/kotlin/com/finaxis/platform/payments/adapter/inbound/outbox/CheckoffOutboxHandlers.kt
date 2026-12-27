package com.finaxis.platform.payments.adapter.inbound.outbox

import com.finaxis.platform.common.jobs.deterministicJobId
import com.finaxis.platform.common.transitions.OutboxHandlerHints
import com.finaxis.platform.payments.adapter.inbound.jobrunr.BuildCheckoffScheduleJobRequest
import com.finaxis.platform.payments.adapter.inbound.jobrunr.CreditRemittanceJobRequest
import com.finaxis.platform.payments.adapter.inbound.jobrunr.ReadRemittanceJobRequest
import com.finaxis.platform.payments.domain.CheckoffCreditingRequested
import com.finaxis.platform.payments.domain.CheckoffRemittanceUploaded
import com.finaxis.platform.payments.domain.CheckoffScheduleRequested
import io.namastack.outbox.annotation.OutboxHandler
import org.jobrunr.scheduling.JobRequestScheduler
import org.springframework.context.annotation.ImportRuntimeHints
import org.springframework.stereotype.Component

/** What happens after a deduction schedule is asked for, and after the employer answers it. */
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

    /** Queues the reading of what an employer deducted: one job for each file. */
    @OutboxHandler(id = "payments.read-checkoff-remittance")
    fun read(event: CheckoffRemittanceUploaded) {
        jobs.enqueue(
            deterministicJobId("checkoff-remittance:${event.checkoffRemittanceId}:read"),
            ReadRemittanceJobRequest(event.organisationId, event.checkoffRemittanceId),
        )
    }

    /** Queues the crediting of the members: one job each time it is asked for. */
    @OutboxHandler(id = "payments.credit-checkoff-remittance")
    fun credit(event: CheckoffCreditingRequested) {
        jobs.enqueue(
            deterministicJobId(
                "checkoff-remittance:${event.checkoffRemittanceId}:credit:${event.version}",
            ),
            CreditRemittanceJobRequest(event.organisationId, event.checkoffRemittanceId),
        )
    }
}

/** The native image's metadata for [CheckoffOutboxHandlers] and the event they take. */
class CheckoffOutboxHints : OutboxHandlerHints(CheckoffOutboxHandlers::class.java)
