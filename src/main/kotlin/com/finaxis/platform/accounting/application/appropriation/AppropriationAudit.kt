package com.finaxis.platform.accounting.application.appropriation

import com.finaxis.platform.accounting.application.AccountingAuditCommands
import com.finaxis.platform.accounting.application.ControlAttempt
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.SurplusAppropriation
import com.finaxis.platform.common.audit.AuditSeverity
import java.util.UUID

private const val RESOURCE_TYPE = "SURPLUS_APPROPRIATION"

/** The control attempt of one act on an appropriation. */
internal fun appropriationAttempt(
    context: AccountingContext,
    action: String,
    appropriationId: UUID?,
) = ControlAttempt(
    actorId = context.actorId,
    organisationId = context.organisationId,
    action = action,
    resourceType = RESOURCE_TYPE,
    resourceId = appropriationId,
)

/**
 * The audit command of an appropriation act: its state, posting date, line count and lengths,
 * never an amount, a narrative or a reason (#366). The calling service records it.
 */
internal fun appropriationAuditCommand(
    context: AccountingContext,
    action: String,
    appropriation: SurplusAppropriation,
    severity: AuditSeverity,
    facts: Map<String, Any?> = emptyMap(),
) = AccountingAuditCommands.success(
    actorId = context.actorId,
    organisationId = context.organisationId,
    action = action,
    resourceType = RESOURCE_TYPE,
    resourceId = appropriation.id,
    severity = severity,
    facts =
        mapOf(
            AccountingAuditCommands.STATUS to appropriation.status.name,
            AccountingAuditCommands.POSTING_DATE to appropriation.postingDate.toString(),
            AccountingAuditCommands.LINE_COUNT to appropriation.lines.size,
        ) + facts,
)
