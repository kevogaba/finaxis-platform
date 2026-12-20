package com.finaxis.platform.lifecycle.application.calendar

import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.lifecycle.domain.BusinessCalendarAuditActions
import com.finaxis.platform.lifecycle.domain.ClosureStatus
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The audit rows of the business calendar (#507, decision L): one `MEDIUM` row per act, holding
 * identifiers and states only. A holiday's name and citation, a closure's date and every reason
 * stay out of the row, because `audit_event` is append-only and read by every `audit.view` holder
 * (ADR 0007). The values are recorded in the configuration change log instead, in the same
 * transaction as the act.
 *
 * A holiday is a platform record, so its row is written under the `PLATFORM` organisation (ADR
 * 0060 Q4).
 */
@Component
class BusinessCalendarAudit(
    private val auditService: AuditService,
) {
    /** Records a holiday act ([action]) with its market and the status it leaves the holiday in. */
    fun holiday(
        action: String,
        actorId: UUID,
        holiday: MarketHoliday,
    ) {
        auditService.record(
            AuditCommand(
                actorType = USER_ACTOR,
                actorId = actorId.toString(),
                tenantId = PlatformOrganisation.ID.toString(),
                action = action,
                resourceType = BusinessCalendarAuditActions.HOLIDAY_RESOURCE,
                resourceId = holiday.id.toString(),
                outcome = AuditOutcome.SUCCESS,
                severity = AuditSeverity.MEDIUM,
                metadata =
                    mapOf(
                        METADATA_MARKET_CODE to holiday.marketCode,
                        METADATA_STATUS to holiday.status.name,
                    ),
            ),
        )
    }

    /**
     * Records a closure act ([action]) with the status it leaves the closure in, its scope and,
     * for a reject or a cancel, the length of its reason (decision L). The date and the reason
     * text stay out of the row.
     */
    fun closure(
        action: String,
        actorId: UUID,
        closure: BusinessCalendarClosure,
        status: ClosureStatus,
        reasonLength: Int?,
    ) {
        val metadata =
            buildMap {
                put(METADATA_SCOPE, scopeOf(closure))
                put(METADATA_STATUS, status.name)
                reasonLength?.let { put(METADATA_REASON_LENGTH, it) }
            }
        auditService.record(closureCommand(action, actorId, closure, metadata))
    }

    /**
     * Records a refused second-person act (decision M) as `DENIED`, with [code] as its reason. It
     * goes through [AuditService.recordIndependently], because the caller's transaction then
     * rolls back and would take a row written inside it.
     */
    fun closureRefused(
        action: String,
        actorId: UUID,
        closure: BusinessCalendarClosure,
        code: String,
    ) {
        val command =
            closureCommand(action, actorId, closure, mapOf(METADATA_SCOPE to scopeOf(closure)))
                .copy(outcome = AuditOutcome.DENIED, severity = AuditSeverity.HIGH, reason = code)
        auditService.recordIndependently(command)
    }

    private fun closureCommand(
        action: String,
        actorId: UUID,
        closure: BusinessCalendarClosure,
        metadata: Map<String, Any?>,
    ) = AuditCommand(
        actorType = USER_ACTOR,
        actorId = actorId.toString(),
        tenantId = closure.organisationId.toString(),
        action = action,
        resourceType = BusinessCalendarAuditActions.CLOSURE_RESOURCE,
        resourceId = closure.id.toString(),
        outcome = AuditOutcome.SUCCESS,
        branchId = closure.branchId?.toString(),
        severity = AuditSeverity.MEDIUM,
        metadata = metadata,
    )

    private fun scopeOf(closure: BusinessCalendarClosure): String =
        if (closure.branchId == null) SCOPE_TENANT else SCOPE_BRANCH

    private companion object {
        const val USER_ACTOR = "USER"
        const val METADATA_MARKET_CODE = "marketCode"
        const val METADATA_STATUS = "status"
        const val METADATA_SCOPE = "scope"
        const val METADATA_REASON_LENGTH = "reasonLength"
        const val SCOPE_TENANT = "TENANT"
        const val SCOPE_BRANCH = "BRANCH"
    }
}
