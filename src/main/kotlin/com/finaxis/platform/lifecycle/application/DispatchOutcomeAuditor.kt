package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.toAuditFailureReason
import com.finaxis.platform.common.integration.IntegrationException
import com.finaxis.platform.common.integration.failureKind
import com.finaxis.platform.common.jobs.JobAttempts
import com.finaxis.platform.lifecycle.application.port.outbound.UserProvisioningDispatchStore
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * The failure detail a dispatch keeps in `identity_dispatch_log.last_error`: the closed
 * [InitialAdministratorBootstrapFailureCode] for this failure's type, a colon, and the failure kind
 * of an external call or the class name of anything else, for example
 * `IDENTITY_PROVIDER_FAILED:RATE_LIMITED` or `INVALID_STATE:IllegalStateException`. The message is
 * never used, since it can carry an email address or identity-provider output. Historic rows keep
 * what they stored.
 */
fun Throwable.toDispatchFailureDetail(): String {
    val specific = (this as? IntegrationException)?.kind?.name ?: javaClass.simpleName
    return "${InitialAdministratorBootstrapFailureCode.from(this).name}:$specific"
}

/** The dispatch a job works on, as its state changes and audit rows name it. */
data class DispatchReference(
    val dispatchKey: String,
    val externalSystemRef: String,
    val action: String,
    val organisationId: UUID,
    val userId: UUID,
    val actorId: UUID,
)

/**
 * Wraps a dispatch-state update and its audit record in one transaction. Without this, a crash or
 * failure between the two writes could leave a dispatch marked succeeded/failed with no matching
 * audit row - and a JobRunr retry's idempotent `SUCCEEDED`/`FAILED` guard would then skip the
 * dispatch permanently, silently losing the audit trail forever.
 */
@Component
class DispatchOutcomeAuditor(
    private val store: UserProvisioningDispatchStore,
    private val auditService: AuditService,
    private val attempts: JobAttempts,
) {
    /**
     * Records that the running job attempt failed (ADR 0063, decision 13). While a retry follows,
     * the dispatch stays PENDING with this failure as its last one; when none does, it becomes
     * FAILED. Only the first and the final failure are audited.
     */
    @Transactional
    fun recordAttemptFailure(
        dispatch: DispatchReference,
        failure: Throwable,
    ) {
        val attempt = attempts.current()
        val kind = failure.failureKind
        val ended = attempt.endsWith(kind)
        if (ended) {
            store.markDispatchFailed(dispatch.dispatchKey, failure.toDispatchFailureDetail())
        } else {
            store.markDispatchRetrying(dispatch.dispatchKey, failure.toDispatchFailureDetail())
        }
        if (!attempt.isAudited(kind)) return
        auditService.recordExternalDispatch(
            actorId = dispatch.actorId,
            tenantId = dispatch.organisationId,
            action = dispatch.action,
            outcome = AuditOutcome.FAILURE,
            externalSystemRef = dispatch.externalSystemRef,
            resourceType = USER_RESOURCE,
            resourceId = dispatch.userId.toString(),
            reason = failure.toAuditFailureReason(),
            metadata =
                mapOf(
                    "dispatchKey" to dispatch.dispatchKey,
                    "failureKind" to kind.name,
                    "retrying" to !ended,
                ),
            subjectUserId = dispatch.userId,
        )
    }

    /**
     * Marks the dispatch succeeded and records its audit event atomically. [subjectUserId] is the
     * user the dispatch is for (the dispatch's own user, never the actor).
     */
    @Transactional
    // Called by handlers outside this change set with named arguments; kept as is.
    @Suppress("LongParameterList")
    fun recordSuccess(
        dispatchKey: String,
        dispatchRef: String,
        externalSystemRef: String,
        actorId: UUID,
        tenantId: UUID,
        action: String,
        resourceId: String,
        subjectUserId: UUID,
        metadata: Map<String, Any?> = emptyMap(),
    ) {
        store.markDispatchSucceeded(dispatchKey, dispatchRef)
        auditService.recordExternalDispatch(
            actorId = actorId,
            tenantId = tenantId,
            action = action,
            outcome = AuditOutcome.SUCCESS,
            externalSystemRef = externalSystemRef,
            resourceType = USER_RESOURCE,
            resourceId = resourceId,
            metadata = metadata,
            subjectUserId = subjectUserId,
        )
    }

    /**
     * Marks the dispatch failed and records its audit event atomically. [detail] is the failure
     * detail kept in the dispatch-tracking table (`identity_dispatch_log.last_error`): the closed
     * failure code and the exception class name, from [toDispatchFailureDetail], never the
     * exception message. [reason] is the bounded, content-free value persisted to the audit trail,
     * which `AuditEventController` returns to audit API callers verbatim.
     */
    @Transactional
    // Called by handlers outside this change set with named arguments; kept as is.
    @Suppress("LongParameterList")
    fun recordFailure(
        dispatchKey: String,
        externalSystemRef: String,
        actorId: UUID,
        tenantId: UUID,
        action: String,
        resourceId: String,
        subjectUserId: UUID,
        reason: String,
        detail: String = reason,
        metadata: Map<String, Any?> = emptyMap(),
    ) {
        store.markDispatchFailed(dispatchKey, detail)
        auditService.recordExternalDispatch(
            actorId = actorId,
            tenantId = tenantId,
            action = action,
            outcome = AuditOutcome.FAILURE,
            externalSystemRef = externalSystemRef,
            resourceType = USER_RESOURCE,
            resourceId = resourceId,
            reason = reason,
            metadata = metadata,
            subjectUserId = subjectUserId,
        )
    }

    private companion object {
        const val USER_RESOURCE = "USER"
    }
}
