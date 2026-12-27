package com.finaxis.platform.payments.application

import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.payments.application.cheque.Cheque
import com.finaxis.platform.payments.domain.ChequeStatus
import java.util.UUID

/**
 * Builds the audit commands of cheques (#580) by the rule of [PaymentAuditCommands]: no amount, no
 * number of a cheque and nothing typed about its drawer, only ids and enumeration names.
 */
object ChequeAuditCommands {
    /** [actorId] did [action], which left [cheque] as it is. */
    fun act(
        action: String,
        actorId: UUID,
        cheque: Cheque,
    ): AuditCommand =
        AuditCommand(
            actorType = "USER",
            actorId = actorId.toString(),
            tenantId = cheque.organisationId.toString(),
            action = action,
            resourceType = "CHEQUE",
            resourceId = cheque.id.toString(),
            outcome = AuditOutcome.SUCCESS,
            severity = if (cheque.status in UNDONE) AuditSeverity.HIGH else AuditSeverity.INFO,
            branchId = cheque.subject.branchId.toString(),
            metadata =
                buildMap {
                    put("direction", cheque.direction.name)
                    put("status", cheque.status.name)
                    put("settlementAccountId", cheque.settlementAccountId.toString())
                    cheque.receiptId?.let { put("receiptId", it.toString()) }
                    cheque.payoutId?.let { put("payoutId", it.toString()) }
                    cheque.subject.memberId?.let { put("memberId", it.toString()) }
                    cheque.bounce?.let {
                        put("bounceReason", it.reason.name)
                        put("feeCharged", it.fee != null)
                    }
                },
        )

    private val UNDONE = setOf(ChequeStatus.BOUNCED, ChequeStatus.CANCELLED)
}
