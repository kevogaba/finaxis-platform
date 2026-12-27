package com.finaxis.platform.payments.application

import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.payments.application.treasury.TreasuryTransfer
import java.util.UUID

/**
 * Builds the audit commands of money moved between tills and settlement accounts (#576) by the rule
 * of [PaymentAuditCommands]: no amount, no reference of a bank and no typed text.
 */
object TreasuryAuditCommands {
    /** An act on [transfer] at [branchId], or its refusal when [refusalCode] is given. */
    fun transfer(
        action: String,
        actorId: UUID,
        branchId: UUID,
        transfer: TreasuryTransfer,
        refusalCode: String? = null,
    ): AuditCommand =
        AuditCommand(
            actorType = "USER",
            actorId = actorId.toString(),
            tenantId = transfer.organisationId.toString(),
            action = action,
            resourceType = "TREASURY_TRANSFER",
            resourceId = transfer.id.toString(),
            outcome = if (refusalCode == null) AuditOutcome.SUCCESS else AuditOutcome.DENIED,
            severity = AuditSeverity.HIGH,
            branchId = branchId.toString(),
            metadata =
                buildMap {
                    put("fromId", transfer.from.id.toString())
                    put("toId", transfer.to.id.toString())
                    put("expectedOn", transfer.expectedOn.toString())
                    put("status", transfer.status.name)
                    transfer.sentJournalId?.let { put("sentJournalId", it.toString()) }
                    transfer.receipt?.let { put("journalEntryId", it.journalEntryId.toString()) }
                    if (transfer.decision?.selfApproved == true) put("selfApproved", true)
                    refusalCode?.let { put("refusalCode", it) }
                },
        )
}
