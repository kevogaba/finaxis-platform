package com.finaxis.platform.payments.application

import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.payments.application.checkoff.CheckoffRemittance
import java.util.UUID

/**
 * Builds the audit commands of employers' remittances (#581) by the rule of
 * [PaymentAuditCommands]: ids, enumeration names and counts, never an amount, a payroll number or
 * what somebody typed.
 */
object RemittanceAuditCommands {
    /** An act on [remittance], refused when [refusalCode] says why. */
    fun of(
        action: String,
        actorId: UUID,
        remittance: CheckoffRemittance,
        refusalCode: String? = null,
    ): AuditCommand =
        AuditCommand(
            actorType = "USER",
            actorId = actorId.toString(),
            tenantId = remittance.organisationId.toString(),
            action = action,
            resourceType = "CHECKOFF_REMITTANCE",
            resourceId = remittance.id.toString(),
            outcome = if (refusalCode == null) AuditOutcome.SUCCESS else AuditOutcome.DENIED,
            severity = AuditSeverity.HIGH,
            metadata =
                buildMap {
                    put("checkoffCycleId", remittance.cycleId.toString())
                    put("fileProfileId", remittance.fileProfileId.toString())
                    put("status", remittance.status.name)
                    remittance.total?.let { put("lineCount", it.lineCount) }
                    remittance.payment?.let {
                        put("receiptId", it.receiptId.toString())
                        put("unpaidCount", it.unpaidCount)
                    }
                    if (remittance.selfApproved) put("selfApproved", true)
                    refusalCode?.let { put("refusalCode", it) }
                },
        )
}
