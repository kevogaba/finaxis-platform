package com.finaxis.platform.deposits.adapter.inbound.outbox

import com.finaxis.platform.common.jobs.deterministicJobId
import com.finaxis.platform.common.transitions.OutboxHandlerHints
import com.finaxis.platform.deposits.adapter.outbound.jobrunr.ComputeInterestJobRequest
import com.finaxis.platform.deposits.adapter.outbound.jobrunr.PayInterestJobRequest
import com.finaxis.platform.deposits.adapter.outbound.jobrunr.PostInterestJobRequest
import com.finaxis.platform.deposits.domain.InterestApproved
import com.finaxis.platform.deposits.domain.InterestDeclared
import com.finaxis.platform.deposits.domain.InterestPaymentRequested
import io.namastack.outbox.annotation.OutboxHandler
import org.jobrunr.scheduling.JobRequestScheduler
import org.springframework.context.annotation.ImportRuntimeHints
import org.springframework.stereotype.Component

/** What happens after an act on deposits commits. */
@Component
@ImportRuntimeHints(DepositOutboxHints::class)
class DepositOutboxHandlers(
    private val jobs: JobRequestScheduler,
) {
    /** Works out what the accounts earn: one job for each declaration. */
    @OutboxHandler(id = "deposits.compute-interest")
    fun computeInterest(event: InterestDeclared) {
        jobs.enqueue(
            deterministicJobId("deposit-interest-computation:${event.declarationId}"),
            ComputeInterestJobRequest(event.organisationId, event.declarationId),
        )
    }

    /** Posts approved interest: one job for each declaration, which is approved once. */
    @OutboxHandler(id = "deposits.post-interest")
    fun postInterest(event: InterestApproved) {
        jobs.enqueue(
            deterministicJobId("deposit-interest-posting:${event.declarationId}"),
            PostInterestJobRequest(event.organisationId, event.declarationId),
        )
    }

    /** Pays posted interest: one job for each time it was asked for. */
    @OutboxHandler(id = "deposits.pay-interest")
    fun payInterest(event: InterestPaymentRequested) {
        jobs.enqueue(
            deterministicJobId("deposit-interest-payment:${event.requestId}"),
            PayInterestJobRequest(event.organisationId, event.declarationId, event.actorId),
        )
    }
}

/** The native image's metadata for [DepositOutboxHandlers] and the events they take. */
class DepositOutboxHints : OutboxHandlerHints(DepositOutboxHandlers::class.java)
