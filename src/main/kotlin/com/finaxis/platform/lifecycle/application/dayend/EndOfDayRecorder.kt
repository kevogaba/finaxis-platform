package com.finaxis.platform.lifecycle.application.dayend

import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.lifecycle.domain.EndOfDayAuditActions
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The audit rows of the overrides (#582): one `HIGH` row for each act, with the day, the checks and
 * the status, and never a reason, which stays on the override.
 */
@Component
class EndOfDayRecorder(
    private val auditService: AuditService,
) {
    /** Records one act in the act's own transaction. */
    fun act(
        action: String,
        actorId: UUID,
        override: EndOfDayOverride,
    ) {
        auditService.record(command(action, actorId, override))
    }

    /** Records the authorisation, named here so the high-risk audit coverage rule can see it. */
    fun approved(
        actorId: UUID,
        override: EndOfDayOverride,
    ) = act(EndOfDayAuditActions.APPROVE, actorId, override)

    /** Records a refused act as `DENIED`, in its own transaction so the rollback keeps it. */
    fun refused(
        action: String,
        actorId: UUID,
        override: EndOfDayOverride,
        code: String,
    ) {
        auditService.recordIndependently(
            command(action, actorId, override).copy(outcome = AuditOutcome.DENIED, reason = code),
        )
    }

    private fun command(
        action: String,
        actorId: UUID,
        override: EndOfDayOverride,
    ) = AuditCommand(
        actorType = "USER",
        actorId = actorId.toString(),
        tenantId = override.organisationId.toString(),
        action = action,
        resourceType = EndOfDayAuditActions.RESOURCE,
        resourceId = override.id.toString(),
        outcome = AuditOutcome.SUCCESS,
        severity = AuditSeverity.HIGH,
        metadata =
            mapOf(
                "businessDate" to override.businessDate.toString(),
                "failedChecks" to override.failedChecks.joinToString(","),
                "status" to override.status.name,
                "selfApproved" to override.selfApproved,
            ),
    )
}
