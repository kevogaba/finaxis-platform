package com.finaxis.platform.notifications.adapter.inbound.outbox

import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.rootCauseClassNameOrUnavailable
import com.finaxis.platform.common.audit.toAuditFailureReason
import com.finaxis.platform.common.audit.toMessageFreeStackTraceOrUnavailable
import com.finaxis.platform.common.integration.failureKind
import com.finaxis.platform.common.jobs.JobAttempts
import com.finaxis.platform.common.jobs.JobFailureException
import com.finaxis.platform.common.jobs.JobStepGuard
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.notifications.application.dispatch.MemberMessageSender
import org.jobrunr.jobs.lambdas.JobRequest
import org.jobrunr.jobs.lambdas.JobRequestHandler
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.UUID

/** Sends one dispatch; identifiers only, because JobRunr stores it. */
data class SendMemberMessageJobRequest
    @JvmOverloads
    constructor(
        val organisationId: UUID = UUID(0, 0),
        val dispatchId: UUID = UUID(0, 0),
    ) : JobRequest {
        override fun getJobRequestHandler(): Class<out JobRequestHandler<*>> =
            SendMemberMessageJobRequestHandler::class.java
    }

/**
 * Runs [MemberMessageSender], whose gateway call is a job step. The
 * first and the final failure are audited; what is thrown carries only the failure's class name,
 * because its message could quote an address.
 */
@Component
class SendMemberMessageJobRequestHandler(
    private val sender: MemberMessageSender,
    private val jobStepGuard: JobStepGuard,
    private val auditService: AuditService,
    private val attempts: JobAttempts,
) : JobRequestHandler<SendMemberMessageJobRequest> {
    @Suppress("TooGenericExceptionCaught") // every failure, whatever its type, is sanitised
    override fun run(jobRequest: SendMemberMessageJobRequest) {
        try {
            sender.send(jobRequest.organisationId, jobRequest.dispatchId, jobStepGuard)
        } catch (ex: Exception) {
            logFailure(jobRequest, ex)
            // A database outage may be the failure itself: it must not replace this one.
            runCatching { recordFailure(jobRequest, ex) }
                .onFailure { logFailure(jobRequest, it) }
            throw JobFailureException(ex.toAuditFailureReason(), ex)
        }
    }

    private fun recordFailure(
        jobRequest: SendMemberMessageJobRequest,
        cause: Throwable,
    ) {
        val attempt = attempts.current()
        val kind = cause.failureKind
        val ends = attempt.endsWith(kind)
        sender.failed(jobRequest.organisationId, jobRequest.dispatchId, kind, ends)
        if (!attempt.isAudited(kind)) return
        auditService.recordExternalDispatch(
            actorId = SystemActor.ID,
            tenantId = jobRequest.organisationId,
            action = "notification.send",
            outcome = AuditOutcome.FAILURE,
            externalSystemRef = "MEMBER_MESSAGE",
            resourceType = "NOTIFICATION_DISPATCH",
            resourceId = jobRequest.dispatchId.toString(),
            reason = cause.toAuditFailureReason(),
            metadata = mapOf("failureKind" to kind.name, "retrying" to !ends),
        )
    }

    private fun logFailure(
        jobRequest: SendMemberMessageJobRequest,
        cause: Throwable,
    ) {
        log.warn(
            "Member message job for dispatch {} failed: exceptionClass={} rootCauseClass={}\n{}",
            jobRequest.dispatchId,
            cause.javaClass.name,
            cause.rootCauseClassNameOrUnavailable(),
            cause.toMessageFreeStackTraceOrUnavailable(),
        )
    }

    private companion object {
        private val log = LoggerFactory.getLogger(SendMemberMessageJobRequestHandler::class.java)
    }
}
