package com.finaxis.platform.deposits.adapter.outbound.jobrunr

import com.finaxis.platform.common.audit.rootCauseClassNameOrUnavailable
import com.finaxis.platform.common.audit.toMessageFreeStackTraceOrUnavailable
import com.finaxis.platform.common.jobs.JobFailureException
import com.finaxis.platform.deposits.application.declaration.InterestComputation
import org.jobrunr.jobs.lambdas.JobRequest
import org.jobrunr.jobs.lambdas.JobRequestHandler
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.UUID

/** Works out what accounts earn under a declaration (#593); it names ids only. */
data class ComputeInterestJobRequest
    @JvmOverloads
    constructor(
        val organisationId: UUID = UUID(0, 0),
        val declarationId: UUID = UUID(0, 0),
    ) : JobRequest {
        /** Identifies the Spring-managed handler that processes this background job. */
        override fun getJobRequestHandler(): Class<out JobRequestHandler<*>> =
            ComputeInterestJobRequestHandler::class.java
    }

/**
 * Runs [InterestComputation]. It commits whole or not at all, and does nothing once it did. The
 * failure is logged and passed on without its message (ADR 0063).
 */
@Component
class ComputeInterestJobRequestHandler(
    private val interest: InterestComputation,
) : JobRequestHandler<ComputeInterestJobRequest> {
    // Every failure is logged message-free and replaced, so no message reaches JobRunr.
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    override fun run(jobRequest: ComputeInterestJobRequest) {
        try {
            interest.compute(jobRequest.organisationId, jobRequest.declarationId)
        } catch (failure: Exception) {
            log.warn(
                "Interest computation failed: declarationId={} exceptionClass={} " +
                    "rootCauseClass={}\n{}",
                jobRequest.declarationId,
                failure.javaClass.name,
                failure.rootCauseClassNameOrUnavailable(),
                failure.toMessageFreeStackTraceOrUnavailable(),
            )
            throw JobFailureException(failure.javaClass.name, failure)
        }
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(ComputeInterestJobRequestHandler::class.java)
    }
}
