package com.finaxis.platform.deposits.adapter.outbound.jobrunr

import com.finaxis.platform.common.audit.rootCauseClassNameOrUnavailable
import com.finaxis.platform.common.audit.toMessageFreeStackTraceOrUnavailable
import com.finaxis.platform.common.jobs.JobFailureException
import com.finaxis.platform.deposits.application.declaration.DeclaredInterestRunner
import org.jobrunr.jobs.lambdas.JobRequest
import org.jobrunr.jobs.lambdas.JobRequestHandler
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.UUID

/** Posts approved interest (#593); it names ids only. */
data class PostInterestJobRequest
    @JvmOverloads
    constructor(
        val organisationId: UUID = UUID(0, 0),
        val declarationId: UUID = UUID(0, 0),
    ) : JobRequest {
        /** Identifies the Spring-managed handler that processes this background job. */
        override fun getJobRequestHandler(): Class<out JobRequestHandler<*>> =
            PostInterestJobRequestHandler::class.java
    }

/**
 * Runs [DeclaredInterestRunner]. A batch commits whole or not at all and is never posted twice, so
 * a retry goes on where the last run stopped. The failure is logged and passed on without its
 * message (ADR 0063).
 */
@Component
class PostInterestJobRequestHandler(
    private val interest: DeclaredInterestRunner,
) : JobRequestHandler<PostInterestJobRequest> {
    // Every failure is logged message-free and replaced, so no message reaches JobRunr.
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    override fun run(jobRequest: PostInterestJobRequest) {
        try {
            interest.post(jobRequest.organisationId, jobRequest.declarationId)
        } catch (failure: Exception) {
            log.warn(
                "Interest posting failed: declarationId={} exceptionClass={} rootCauseClass={}\n{}",
                jobRequest.declarationId,
                failure.javaClass.name,
                failure.rootCauseClassNameOrUnavailable(),
                failure.toMessageFreeStackTraceOrUnavailable(),
            )
            throw JobFailureException(failure.javaClass.name, failure)
        }
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(PostInterestJobRequestHandler::class.java)
    }
}
