package com.finaxis.platform.payments.adapter.inbound.outbox

import com.finaxis.platform.common.jobs.deterministicJobId
import com.finaxis.platform.common.transitions.OutboxHandlerHints
import com.finaxis.platform.payments.adapter.inbound.jobrunr.IssuePayoutBatchJobRequest
import com.finaxis.platform.payments.domain.PayoutBatchApproved
import io.namastack.outbox.annotation.OutboxHandler
import org.jobrunr.scheduling.JobRequestScheduler
import org.springframework.context.annotation.ImportRuntimeHints
import org.springframework.stereotype.Component

/** What happens after a batch of payouts is approved. */
@Component
@ImportRuntimeHints(PayoutOutboxHints::class)
class PayoutOutboxHandlers(
    private val jobs: JobRequestScheduler,
) {
    /** Queues the posting: one job for each batch. */
    @OutboxHandler(id = "payments.issue-payout-batch")
    fun issue(event: PayoutBatchApproved) {
        jobs.enqueue(
            deterministicJobId("payout-batch-issue:${event.payoutBatchId}"),
            IssuePayoutBatchJobRequest(event.organisationId, event.payoutBatchId),
        )
    }
}

/** The native image's metadata for [PayoutOutboxHandlers] and the event they take. */
class PayoutOutboxHints : OutboxHandlerHints(PayoutOutboxHandlers::class.java)
