package com.finaxis.platform.payments.adapter.inbound.jobrunr

import com.finaxis.platform.common.audit.rootCauseClassNameOrUnavailable
import com.finaxis.platform.common.audit.toAuditFailureReason
import com.finaxis.platform.common.audit.toMessageFreeStackTraceOrUnavailable
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.jobs.JobFailureException
import com.finaxis.platform.payments.application.payout.PayoutBatchIssuing
import org.jobrunr.jobs.lambdas.JobRequest
import org.jobrunr.jobs.lambdas.JobRequestHandler
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.UUID

/** Posts the payouts of one approved batch; identifiers only, because JobRunr stores it. */
data class IssuePayoutBatchJobRequest
    @JvmOverloads
    constructor(
        val organisationId: UUID = UUID(0, 0),
        val payoutBatchId: UUID = UUID(0, 0),
    ) : JobRequest {
        override fun getJobRequestHandler(): Class<out JobRequestHandler<*>> =
            IssuePayoutBatchJobRequestHandler::class.java
    }

/**
 * Runs the postings inside the tenant's data scope. What is thrown carries only the failure's
 * class name, because a message could name a member.
 */
@Component
class IssuePayoutBatchJobRequestHandler(
    private val issuing: PayoutBatchIssuing,
) : JobRequestHandler<IssuePayoutBatchJobRequest> {
    @Suppress("TooGenericExceptionCaught") // every failure, whatever its type, is sanitised
    override fun run(jobRequest: IssuePayoutBatchJobRequest) {
        try {
            TenantDataScope.within(jobRequest.organisationId) {
                issuing.run(jobRequest.organisationId, jobRequest.payoutBatchId)
            }
        } catch (ex: Exception) {
            log.warn(
                "Issuing payout batch {} failed: exceptionClass={} rootCauseClass={}\n{}",
                jobRequest.payoutBatchId,
                ex.javaClass.name,
                ex.rootCauseClassNameOrUnavailable(),
                ex.toMessageFreeStackTraceOrUnavailable(),
            )
            throw JobFailureException(ex.toAuditFailureReason(), ex)
        }
    }

    private companion object {
        private val log = LoggerFactory.getLogger(IssuePayoutBatchJobRequestHandler::class.java)
    }
}
