package com.finaxis.platform.payments.application

import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.payments.application.dayend.DayEndCarryForward
import com.finaxis.platform.payments.application.reconciliation.ReconciliationException
import com.finaxis.platform.payments.domain.PaymentAuditActions
import java.util.UUID

/**
 * Builds the audit commands of exceptions (#579) by the rule of [PaymentAuditCommands]: no amount,
 * no reference of a bank and no typed text, only ids and enumeration names.
 */
object ReconciliationAuditCommands {
    /** The [action]: [actorId] settled [exception], or was refused when [refusalCode] says why. */
    fun resolution(
        action: String,
        actorId: UUID,
        exception: ReconciliationException,
        refusalCode: String? = null,
    ): AuditCommand =
        AuditCommand(
            actorType = "USER",
            actorId = actorId.toString(),
            tenantId = exception.organisationId.toString(),
            action = action,
            resourceType = "RECONCILIATION_EXCEPTION",
            resourceId = exception.id.toString(),
            outcome = if (refusalCode == null) AuditOutcome.SUCCESS else AuditOutcome.DENIED,
            severity = AuditSeverity.HIGH,
            metadata =
                buildMap {
                    put("reason", exception.subject.reason.name)
                    put("settlementAccountId", exception.subject.settlementAccountId.toString())
                    exception.subject.lineId?.let { put("statementLineId", it.toString()) }
                    exception.subject.record?.let {
                        put("recordKind", it.kind.name)
                        put("recordId", it.id.toString())
                    }
                    exception.settlement?.let { settled ->
                        put("resolution", settled.resolution.name)
                        settled.journalId?.let { put("journalEntryId", it.toString()) }
                        if (settled.independenceWaived) put("independenceWaived", true)
                    }
                    refusalCode?.let { put("refusalCode", it) }
                },
        )

    /** Somebody said why [carried] stays open for one business day; the reason is not here. */
    fun carriedForward(carried: DayEndCarryForward): AuditCommand =
        AuditCommand(
            actorType = "USER",
            actorId = carried.createdBy.toString(),
            tenantId = carried.organisationId.toString(),
            action = PaymentAuditActions.DAY_END_CARRY_FORWARD,
            resourceType = "DAY_END_CARRY_FORWARD",
            resourceId = carried.id.toString(),
            outcome = AuditOutcome.SUCCESS,
            severity = AuditSeverity.MEDIUM,
            metadata =
                mapOf(
                    "businessDate" to carried.businessDate.toString(),
                    "subjectKind" to carried.subject.kind.name,
                    "subjectId" to carried.subject.id.toString(),
                ),
        )
}
