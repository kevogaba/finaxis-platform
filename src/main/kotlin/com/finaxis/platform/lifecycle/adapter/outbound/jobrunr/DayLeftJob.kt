package com.finaxis.platform.lifecycle.adapter.outbound.jobrunr

import com.finaxis.platform.common.audit.rootCauseClassNameOrUnavailable
import com.finaxis.platform.common.audit.toMessageFreeStackTraceOrUnavailable
import com.finaxis.platform.common.dayend.DayLeftTask
import com.finaxis.platform.common.jobs.JobFailureException
import org.jobrunr.jobs.lambdas.JobRequest
import org.jobrunr.jobs.lambdas.JobRequestHandler
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** Has the task named [task] do its work for the day a tenant has just left behind (#592). */
data class DayLeftJobRequest
    @JvmOverloads
    constructor(
        val task: String = "",
        val organisationId: UUID = UUID(0, 0),
        val businessDate: LocalDate = LocalDate.EPOCH,
    ) : JobRequest {
        /** Identifies the Spring-managed handler that processes this background job. */
        override fun getJobRequestHandler(): Class<out JobRequestHandler<*>> =
            DayLeftJobRequestHandler::class.java
    }

/**
 * Runs one module's [DayLeftTask]. A task catches up by itself and is safe to run twice, so a
 * retry goes on where the last run stopped. The failure is logged and passed on without its
 * message (ADR 0063).
 */
@Component
class DayLeftJobRequestHandler(
    private val tasks: List<DayLeftTask>,
) : JobRequestHandler<DayLeftJobRequest> {
    // Every failure is logged message-free and replaced, so no message reaches JobRunr.
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    override fun run(jobRequest: DayLeftJobRequest) {
        try {
            tasks
                .single { it.name == jobRequest.task }
                .dayLeft(jobRequest.organisationId, jobRequest.businessDate)
        } catch (failure: Exception) {
            log.warn(
                "Day-left task failed: task={} organisationId={} exceptionClass={} " +
                    "rootCauseClass={}\n{}",
                jobRequest.task,
                jobRequest.organisationId,
                failure.javaClass.name,
                failure.rootCauseClassNameOrUnavailable(),
                failure.toMessageFreeStackTraceOrUnavailable(),
            )
            throw JobFailureException(failure.javaClass.name, failure)
        }
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(DayLeftJobRequestHandler::class.java)
    }
}
