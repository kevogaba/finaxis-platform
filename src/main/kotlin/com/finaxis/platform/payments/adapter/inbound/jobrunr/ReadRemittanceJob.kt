package com.finaxis.platform.payments.adapter.inbound.jobrunr

import com.finaxis.platform.common.audit.rootCauseClassNameOrUnavailable
import com.finaxis.platform.common.audit.toAuditFailureReason
import com.finaxis.platform.common.audit.toMessageFreeStackTraceOrUnavailable
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.jobs.JobFailureException
import com.finaxis.platform.payments.application.checkoff.CheckoffRemittanceReading
import org.jobrunr.jobs.lambdas.JobRequest
import org.jobrunr.jobs.lambdas.JobRequestHandler
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.UUID

/** Reads one file of an employer; identifiers only, because JobRunr stores it. */
data class ReadRemittanceJobRequest
    @JvmOverloads
    constructor(
        val organisationId: UUID = UUID(0, 0),
        val checkoffRemittanceId: UUID = UUID(0, 0),
    ) : JobRequest {
        override fun getJobRequestHandler(): Class<out JobRequestHandler<*>> =
            ReadRemittanceJobRequestHandler::class.java
    }

/**
 * Reads the file inside the tenant's data scope. What is thrown carries only the failure's
 * class name, because a message could quote a payroll number.
 */
@Component
class ReadRemittanceJobRequestHandler(
    private val reading: CheckoffRemittanceReading,
) : JobRequestHandler<ReadRemittanceJobRequest> {
    @Suppress("TooGenericExceptionCaught") // every failure, whatever its type, is sanitised
    override fun run(jobRequest: ReadRemittanceJobRequest) {
        try {
            TenantDataScope.within(jobRequest.organisationId) {
                reading.run(
                    jobRequest.organisationId,
                    jobRequest.checkoffRemittanceId,
                )
            }
        } catch (ex: Exception) {
            log.warn(
                "Reading check-off remittance {} failed: exceptionClass={} " +
                    "rootCauseClass={}\n{}",
                jobRequest.checkoffRemittanceId,
                ex.javaClass.name,
                ex.rootCauseClassNameOrUnavailable(),
                ex.toMessageFreeStackTraceOrUnavailable(),
            )
            throw JobFailureException(ex.toAuditFailureReason(), ex)
        }
    }

    private companion object {
        private val log =
            LoggerFactory.getLogger(ReadRemittanceJobRequestHandler::class.java)
    }
}
