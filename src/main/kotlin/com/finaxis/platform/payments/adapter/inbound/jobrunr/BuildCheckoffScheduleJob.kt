package com.finaxis.platform.payments.adapter.inbound.jobrunr

import com.finaxis.platform.common.audit.rootCauseClassNameOrUnavailable
import com.finaxis.platform.common.audit.toAuditFailureReason
import com.finaxis.platform.common.audit.toMessageFreeStackTraceOrUnavailable
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.jobs.JobFailureException
import com.finaxis.platform.payments.application.checkoff.CheckoffScheduleBuilding
import org.jobrunr.jobs.lambdas.JobRequest
import org.jobrunr.jobs.lambdas.JobRequestHandler
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.UUID

/** Builds one deduction schedule; identifiers only, because JobRunr stores it. */
data class BuildCheckoffScheduleJobRequest
    @JvmOverloads
    constructor(
        val organisationId: UUID = UUID(0, 0),
        val checkoffCycleId: UUID = UUID(0, 0),
        val run: Int = 0,
    ) : JobRequest {
        override fun getJobRequestHandler(): Class<out JobRequestHandler<*>> =
            BuildCheckoffScheduleJobRequestHandler::class.java
    }

/**
 * Builds the schedule inside the tenant's data scope. What is thrown carries only the failure's
 * class name, because a message could quote a payroll number.
 */
@Component
class BuildCheckoffScheduleJobRequestHandler(
    private val building: CheckoffScheduleBuilding,
) : JobRequestHandler<BuildCheckoffScheduleJobRequest> {
    @Suppress("TooGenericExceptionCaught") // every failure, whatever its type, is sanitised
    override fun run(jobRequest: BuildCheckoffScheduleJobRequest) {
        try {
            TenantDataScope.within(jobRequest.organisationId) {
                building.run(
                    jobRequest.organisationId,
                    jobRequest.checkoffCycleId,
                    jobRequest.run,
                )
            }
        } catch (ex: Exception) {
            log.warn(
                "Building the schedule of check-off cycle {} failed: exceptionClass={} " +
                    "rootCauseClass={}\n{}",
                jobRequest.checkoffCycleId,
                ex.javaClass.name,
                ex.rootCauseClassNameOrUnavailable(),
                ex.toMessageFreeStackTraceOrUnavailable(),
            )
            throw JobFailureException(ex.toAuditFailureReason(), ex)
        }
    }

    private companion object {
        private val log =
            LoggerFactory.getLogger(BuildCheckoffScheduleJobRequestHandler::class.java)
    }
}
