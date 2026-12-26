package com.finaxis.platform.shares.adapter.inbound.outbox

import com.finaxis.platform.common.jobs.deterministicJobId
import com.finaxis.platform.common.transitions.OutboxHandlerHints
import com.finaxis.platform.shares.adapter.outbound.jobrunr.ComputeDividendJobRequest
import com.finaxis.platform.shares.adapter.outbound.jobrunr.PostDividendJobRequest
import com.finaxis.platform.shares.domain.DividendApproved
import com.finaxis.platform.shares.domain.DividendComputationRequested
import io.namastack.outbox.annotation.OutboxHandler
import org.jobrunr.scheduling.JobRequestScheduler
import org.springframework.context.annotation.ImportRuntimeHints
import org.springframework.stereotype.Component

/** What happens after an act on shares commits. */
@Component
@ImportRuntimeHints(ShareOutboxHints::class)
class ShareOutboxHandlers(
    private val jobs: JobRequestScheduler,
) {
    /** Computes the dividend: one job for each run of a declaration. */
    @OutboxHandler(id = "shares.compute-dividend")
    fun computeDividend(event: DividendComputationRequested) {
        jobs.enqueue(
            deterministicJobId("dividend-computation:${event.declarationId}:${event.run}"),
            ComputeDividendJobRequest(event.organisationId, event.declarationId, event.run),
        )
    }

    /** Posts an approved dividend: one job for each declaration, which is approved once. */
    @OutboxHandler(id = "shares.post-dividend")
    fun postDividend(event: DividendApproved) {
        jobs.enqueue(
            deterministicJobId("dividend-posting:${event.declarationId}"),
            PostDividendJobRequest(event.organisationId, event.declarationId),
        )
    }
}

/** The native image's metadata for [ShareOutboxHandlers] and the event they take. */
class ShareOutboxHints : OutboxHandlerHints(ShareOutboxHandlers::class.java)
