package com.finaxis.platform.member.adapter.inbound.jobrunr

import com.finaxis.platform.common.audit.rootCauseClassNameOrUnavailable
import com.finaxis.platform.common.audit.toAuditFailureReason
import com.finaxis.platform.common.audit.toMessageFreeStackTraceOrUnavailable
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.jobs.JobFailureException
import com.finaxis.platform.member.application.imports.MemberImportDryRun
import org.jobrunr.jobs.lambdas.JobRequest
import org.jobrunr.jobs.lambdas.JobRequestHandler
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.UUID

/** Judges one uploaded file; identifiers only, because JobRunr stores it. */
data class ValidateMemberImportJobRequest
    @JvmOverloads
    constructor(
        val organisationId: UUID = UUID(0, 0),
        val batchId: UUID = UUID(0, 0),
    ) : JobRequest {
        override fun getJobRequestHandler(): Class<out JobRequestHandler<*>> =
            ValidateMemberImportJobRequestHandler::class.java
    }

/**
 * Runs the dry run inside the tenant's data scope. What is thrown carries only the failure's class
 * name, because a message could quote a cell of the file.
 */
@Component
class ValidateMemberImportJobRequestHandler(
    private val dryRun: MemberImportDryRun,
) : JobRequestHandler<ValidateMemberImportJobRequest> {
    @Suppress("TooGenericExceptionCaught") // every failure, whatever its type, is sanitised
    override fun run(jobRequest: ValidateMemberImportJobRequest) {
        try {
            TenantDataScope.within(jobRequest.organisationId) {
                dryRun.run(jobRequest.organisationId, jobRequest.batchId)
            }
        } catch (ex: Exception) {
            log.warn(
                "Member import validation of batch {} failed: exceptionClass={} " +
                    "rootCauseClass={}\n{}",
                jobRequest.batchId,
                ex.javaClass.name,
                ex.rootCauseClassNameOrUnavailable(),
                ex.toMessageFreeStackTraceOrUnavailable(),
            )
            throw JobFailureException(ex.toAuditFailureReason(), ex)
        }
    }

    private companion object {
        private val log =
            LoggerFactory.getLogger(ValidateMemberImportJobRequestHandler::class.java)
    }
}
