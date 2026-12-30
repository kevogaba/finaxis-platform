package com.finaxis.platform.deposits.adapter.outbound.jobrunr

import com.finaxis.platform.common.audit.rootCauseClassNameOrUnavailable
import com.finaxis.platform.common.audit.toMessageFreeStackTraceOrUnavailable
import com.finaxis.platform.common.jobs.JobFailureException
import com.finaxis.platform.deposits.application.declaration.InterestPaymentRunner
import org.jobrunr.jobs.lambdas.JobRequest
import org.jobrunr.jobs.lambdas.JobRequestHandler
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.UUID

/** Pays posted interest for whoever asked (#593); it names ids only. */
data class PayInterestJobRequest
    @JvmOverloads
    constructor(
        val organisationId: UUID = UUID(0, 0),
        val declarationId: UUID = UUID(0, 0),
        val actorId: UUID = UUID(0, 0),
    ) : JobRequest {
        /** Identifies the Spring-managed handler that processes this background job. */
        override fun getJobRequestHandler(): Class<out JobRequestHandler<*>> =
            PayInterestJobRequestHandler::class.java
    }

/**
 * Runs [InterestPaymentRunner]. A share is paid whole and once, so a retry goes on with those that
 * are still owed. The failure is logged and passed on without its message (ADR 0063).
 */
@Component
class PayInterestJobRequestHandler(
    private val interest: InterestPaymentRunner,
) : JobRequestHandler<PayInterestJobRequest> {
    // Every failure is logged message-free and replaced, so no message reaches JobRunr.
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    override fun run(jobRequest: PayInterestJobRequest) {
        try {
            interest.run(
                jobRequest.organisationId,
                jobRequest.declarationId,
                jobRequest.actorId,
            )
        } catch (failure: Exception) {
            log.warn(
                "Interest payment failed: declarationId={} exceptionClass={} rootCauseClass={}\n{}",
                jobRequest.declarationId,
                failure.javaClass.name,
                failure.rootCauseClassNameOrUnavailable(),
                failure.toMessageFreeStackTraceOrUnavailable(),
            )
            throw JobFailureException(failure.javaClass.name, failure)
        }
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(PayInterestJobRequestHandler::class.java)
    }
}
