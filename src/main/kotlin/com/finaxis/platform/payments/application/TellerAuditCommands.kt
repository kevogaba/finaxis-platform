package com.finaxis.platform.payments.application

import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.payments.application.teller.TellerAct
import com.finaxis.platform.payments.application.teller.TellerApproval
import com.finaxis.platform.payments.application.till.HeldTill
import com.finaxis.platform.payments.application.till.Till
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.TellerOperation
import java.util.UUID

/**
 * Builds the audit commands of tellers' limits (#578) by the rule of [PaymentAuditCommands]: no
 * amount, no limit and no typed text, only ids, enumeration names and counts.
 */
object TellerAuditCommands {
    /** An act on [approval] of the holder of [till], refused when [refusalCode] says why. */
    fun approval(
        action: String,
        actorId: UUID,
        till: Till,
        approval: TellerApproval,
        refusalCode: String? = null,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = approval.organisationId.toString(),
            action = action,
            resourceType = "TELLER_APPROVAL",
            resourceId = approval.id.toString(),
            outcome = if (refusalCode == null) AuditOutcome.SUCCESS else AuditOutcome.DENIED,
            severity = AuditSeverity.HIGH,
            branchId = till.branchId.toString(),
            subjectUserId = approval.requestedBy.toString(),
            metadata =
                buildMap {
                    put("tillSessionId", approval.tillSessionId.toString())
                    put("status", approval.status.name)
                    putAll(factsOf(approval.act))
                    approval.receiptId?.let { put("receiptId", it.toString()) }
                    if (approval.selfApproved) put("selfApproved", true)
                    refusalCode?.let { put("refusalCode", it) }
                },
        )

    /** Cash [act] that was refused at the session of [held]. */
    fun refused(
        actorId: UUID,
        held: HeldTill,
        act: TellerAct,
        refusalCode: String,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = held.till.organisationId.toString(),
            action =
                when (act.operation) {
                    TellerOperation.RECEIPT -> PaymentAuditActions.RECEIPT_RECORD
                    TellerOperation.PAYOUT -> PaymentAuditActions.PAYOUT_PAY_CASH
                },
            resourceType = "TILL_SESSION",
            resourceId = held.session.id.toString(),
            outcome = AuditOutcome.DENIED,
            severity = AuditSeverity.HIGH,
            branchId = held.till.branchId.toString(),
            metadata = factsOf(act) + ("refusalCode" to refusalCode),
        )

    private fun factsOf(act: TellerAct): Map<String, Any> =
        buildMap {
            put("operation", act.operation.name)
            put("memberId", act.memberId.toString())
            act.payoutId?.let { put("payoutInstructionId", it.toString()) }
        }

    private const val ACTOR_TYPE_USER = "USER"
}
