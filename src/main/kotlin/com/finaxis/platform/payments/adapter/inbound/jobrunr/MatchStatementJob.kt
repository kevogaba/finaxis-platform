package com.finaxis.platform.payments.adapter.inbound.jobrunr

import com.finaxis.platform.common.audit.rootCauseClassNameOrUnavailable
import com.finaxis.platform.common.audit.toAuditFailureReason
import com.finaxis.platform.common.audit.toMessageFreeStackTraceOrUnavailable
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.jobs.JobFailureException
import com.finaxis.platform.payments.application.reconciliation.StatementMatching
import org.jobrunr.jobs.lambdas.JobRequest
import org.jobrunr.jobs.lambdas.JobRequestHandler
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.UUID

/** Matches the lines of one statement; identifiers only, because JobRunr stores it. */
data class MatchStatementJobRequest
    @JvmOverloads
    constructor(
        val organisationId: UUID = UUID(0, 0),
        val statementImportId: UUID = UUID(0, 0),
    ) : JobRequest {
        override fun getJobRequestHandler(): Class<out JobRequestHandler<*>> =
            MatchStatementJobRequestHandler::class.java
    }

/**
 * Matches the statement inside the tenant's data scope, because a line's text is sealed. What is
 * thrown carries only the failure's class name, because a message could quote a line.
 */
@Component
class MatchStatementJobRequestHandler(
    private val matching: StatementMatching,
) : JobRequestHandler<MatchStatementJobRequest> {
    @Suppress("TooGenericExceptionCaught") // every failure, whatever its type, is sanitised
    override fun run(jobRequest: MatchStatementJobRequest) {
        try {
            TenantDataScope.within(jobRequest.organisationId) {
                matching.run(jobRequest.organisationId, jobRequest.statementImportId)
            }
        } catch (ex: Exception) {
            log.warn(
                "Matching statement import {} failed: exceptionClass={} rootCauseClass={}\n{}",
                jobRequest.statementImportId,
                ex.javaClass.name,
                ex.rootCauseClassNameOrUnavailable(),
                ex.toMessageFreeStackTraceOrUnavailable(),
            )
            throw JobFailureException(ex.toAuditFailureReason(), ex)
        }
    }

    private companion object {
        private val log = LoggerFactory.getLogger(MatchStatementJobRequestHandler::class.java)
    }
}
