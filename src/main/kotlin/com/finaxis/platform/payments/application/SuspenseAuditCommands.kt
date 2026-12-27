package com.finaxis.platform.payments.application

import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.payments.application.suspense.SuspenseItem
import com.finaxis.platform.payments.application.suspense.SuspenseResolution
import java.util.UUID

/**
 * Builds the audit commands of unidentified money (#577) by the rule of [PaymentAuditCommands]: no
 * amount, no reference of a bank and no typed text, only ids, enumeration names and counts.
 */
object SuspenseAuditCommands {
    /** An act on [resolution] of [item], refused when [refusalCode] says why. */
    fun resolution(
        action: String,
        actorId: UUID,
        item: SuspenseItem,
        resolution: SuspenseResolution,
        refusalCode: String? = null,
    ): AuditCommand =
        AuditCommand(
            actorType = "USER",
            actorId = actorId.toString(),
            tenantId = item.organisationId.toString(),
            action = action,
            resourceType = "SUSPENSE_RESOLUTION",
            resourceId = resolution.id.toString(),
            outcome = if (refusalCode == null) AuditOutcome.SUCCESS else AuditOutcome.DENIED,
            severity = AuditSeverity.HIGH,
            branchId = item.branchId.toString(),
            metadata =
                buildMap {
                    put("suspenseItemId", item.id.toString())
                    put("receiptId", item.receiptId.toString())
                    put("status", item.status.name)
                    put("kind", resolution.claim.kind.name)
                    put("resolutionStatus", resolution.status.name)
                    resolution.claim.memberId?.let { put("memberId", it.toString()) }
                    resolution.claim.employerId?.let { put("employerId", it.toString()) }
                    if (resolution.selfApproved) put("selfApproved", true)
                    refusalCode?.let { put("refusalCode", it) }
                },
        )
}
