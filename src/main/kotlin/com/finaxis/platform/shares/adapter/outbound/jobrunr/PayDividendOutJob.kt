package com.finaxis.platform.shares.adapter.outbound.jobrunr

import com.finaxis.platform.common.audit.rootCauseClassNameOrUnavailable
import com.finaxis.platform.common.audit.toMessageFreeStackTraceOrUnavailable
import com.finaxis.platform.common.jobs.JobFailureException
import com.finaxis.platform.shares.application.dividend.DividendPayoutRunner
import org.jobrunr.jobs.lambdas.JobRequest
import org.jobrunr.jobs.lambdas.JobRequestHandler
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.UUID

/** Pays a posted dividend out for [actorId] (#564); it names ids only. */
data class PayDividendOutJobRequest
    @JvmOverloads
    constructor(
        val organisationId: UUID = UUID(0, 0),
        val declarationId: UUID = UUID(0, 0),
        val actorId: UUID = UUID(0, 0),
    ) : JobRequest {
        /** Identifies the Spring-managed handler that processes this background job. */
        override fun getJobRequestHandler(): Class<out JobRequestHandler<*>> =
            PayDividendOutJobRequestHandler::class.java
    }

/**
 * Runs [DividendPayoutRunner]. Each member's allocation commits whole or not at all and is never
 * paid twice, so a retry goes on where the last run stopped. The failure is logged and passed on
 * without its message (ADR 0063).
 */
@Component
class PayDividendOutJobRequestHandler(
    private val payouts: DividendPayoutRunner,
) : JobRequestHandler<PayDividendOutJobRequest> {
    // Every failure is logged message-free and replaced, so no message reaches JobRunr.
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    override fun run(jobRequest: PayDividendOutJobRequest) {
        try {
            payouts.run(
                jobRequest.organisationId,
                jobRequest.declarationId,
                jobRequest.actorId,
            )
        } catch (failure: Exception) {
            log.warn(
                "Dividend payout failed: declarationId={} exceptionClass={} rootCauseClass={}\n{}",
                jobRequest.declarationId,
                failure.javaClass.name,
                failure.rootCauseClassNameOrUnavailable(),
                failure.toMessageFreeStackTraceOrUnavailable(),
            )
            throw JobFailureException(failure.javaClass.name, failure)
        }
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(PayDividendOutJobRequestHandler::class.java)
    }
}
