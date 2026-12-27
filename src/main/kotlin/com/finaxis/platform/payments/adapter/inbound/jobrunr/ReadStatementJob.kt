package com.finaxis.platform.payments.adapter.inbound.jobrunr

import com.finaxis.platform.common.audit.rootCauseClassNameOrUnavailable
import com.finaxis.platform.common.audit.toAuditFailureReason
import com.finaxis.platform.common.audit.toMessageFreeStackTraceOrUnavailable
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.jobs.JobFailureException
import com.finaxis.platform.payments.application.statement.StatementParsing
import org.jobrunr.jobs.lambdas.JobRequest
import org.jobrunr.jobs.lambdas.JobRequestHandler
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.UUID

/** Reads one uploaded statement; identifiers only, because JobRunr stores it. */
data class ReadStatementJobRequest
    @JvmOverloads
    constructor(
        val organisationId: UUID = UUID(0, 0),
        val statementImportId: UUID = UUID(0, 0),
    ) : JobRequest {
        override fun getJobRequestHandler(): Class<out JobRequestHandler<*>> =
            ReadStatementJobRequestHandler::class.java
    }

/**
 * Reads the statement inside the tenant's data scope. What is thrown carries only the failure's
 * class name, because a message could quote the file.
 */
@Component
class ReadStatementJobRequestHandler(
    private val parsing: StatementParsing,
) : JobRequestHandler<ReadStatementJobRequest> {
    @Suppress("TooGenericExceptionCaught") // every failure, whatever its type, is sanitised
    override fun run(jobRequest: ReadStatementJobRequest) {
        try {
            TenantDataScope.within(jobRequest.organisationId) {
                parsing.run(jobRequest.organisationId, jobRequest.statementImportId)
            }
        } catch (ex: Exception) {
            log.warn(
                "Reading statement import {} failed: exceptionClass={} rootCauseClass={}\n{}",
                jobRequest.statementImportId,
                ex.javaClass.name,
                ex.rootCauseClassNameOrUnavailable(),
                ex.toMessageFreeStackTraceOrUnavailable(),
            )
            throw JobFailureException(ex.toAuditFailureReason(), ex)
        }
    }

    private companion object {
        private val log = LoggerFactory.getLogger(ReadStatementJobRequestHandler::class.java)
    }
}
