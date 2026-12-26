package com.finaxis.platform.shares.adapter.outbound.jobrunr

import com.finaxis.platform.common.audit.rootCauseClassNameOrUnavailable
import com.finaxis.platform.common.audit.toMessageFreeStackTraceOrUnavailable
import com.finaxis.platform.common.jobs.JobFailureException
import com.finaxis.platform.shares.application.dividend.DividendComputationService
import org.jobrunr.jobs.lambdas.JobRequest
import org.jobrunr.jobs.lambdas.JobRequestHandler
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.UUID

/** Computes run [run] of a dividend declaration (#559); it names ids only. */
data class ComputeDividendJobRequest
    @JvmOverloads
    constructor(
        val organisationId: UUID = UUID(0, 0),
        val declarationId: UUID = UUID(0, 0),
        val run: Int = 0,
    ) : JobRequest {
        /** Identifies the Spring-managed handler that processes this background job. */
        override fun getJobRequestHandler(): Class<out JobRequestHandler<*>> =
            ComputeDividendJobRequestHandler::class.java
    }

/**
 * Runs [DividendComputationService]. A run commits whole or not at all and is skipped once it is
 * done, so a retry is safe. The failure is logged and passed on without its message (ADR 0063).
 */
@Component
class ComputeDividendJobRequestHandler(
    private val computation: DividendComputationService,
) : JobRequestHandler<ComputeDividendJobRequest> {
    // Every failure is logged message-free and replaced, so no message reaches JobRunr.
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    override fun run(jobRequest: ComputeDividendJobRequest) {
        try {
            computation.compute(
                jobRequest.organisationId,
                jobRequest.declarationId,
                jobRequest.run,
            )
        } catch (failure: Exception) {
            log.warn(
                "Dividend computation failed: declarationId={} run={} exceptionClass={} " +
                    "rootCauseClass={}\n{}",
                jobRequest.declarationId,
                jobRequest.run,
                failure.javaClass.name,
                failure.rootCauseClassNameOrUnavailable(),
                failure.toMessageFreeStackTraceOrUnavailable(),
            )
            throw JobFailureException(failure.javaClass.name, failure)
        }
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(ComputeDividendJobRequestHandler::class.java)
    }
}
