package com.finaxis.platform.member.adapter.inbound.jobrunr

import com.finaxis.platform.common.audit.rootCauseClassNameOrUnavailable
import com.finaxis.platform.common.audit.toAuditFailureReason
import com.finaxis.platform.common.audit.toMessageFreeStackTraceOrUnavailable
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.jobs.JobFailureException
import com.finaxis.platform.member.application.imports.MemberImportApply
import org.jobrunr.jobs.lambdas.JobRequest
import org.jobrunr.jobs.lambdas.JobRequestHandler
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.UUID

/** Applies one approved import; identifiers only, because JobRunr stores it. */
data class ApplyMemberImportJobRequest
    @JvmOverloads
    constructor(
        val organisationId: UUID = UUID(0, 0),
        val batchId: UUID = UUID(0, 0),
    ) : JobRequest {
        override fun getJobRequestHandler(): Class<out JobRequestHandler<*>> =
            ApplyMemberImportJobRequestHandler::class.java
    }

/**
 * Applies an import inside the tenant's data scope. What is thrown carries only the failure's
 * class name, because a message could quote a cell of the file.
 */
@Component
class ApplyMemberImportJobRequestHandler(
    private val apply: MemberImportApply,
) : JobRequestHandler<ApplyMemberImportJobRequest> {
    @Suppress("TooGenericExceptionCaught") // every failure, whatever its type, is sanitised
    override fun run(jobRequest: ApplyMemberImportJobRequest) {
        try {
            TenantDataScope.within(jobRequest.organisationId) {
                apply.run(jobRequest.organisationId, jobRequest.batchId)
            }
        } catch (ex: Exception) {
            log.warn(
                "Applying member import batch {} failed: exceptionClass={} rootCauseClass={}\n{}",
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
            LoggerFactory.getLogger(ApplyMemberImportJobRequestHandler::class.java)
    }
}
