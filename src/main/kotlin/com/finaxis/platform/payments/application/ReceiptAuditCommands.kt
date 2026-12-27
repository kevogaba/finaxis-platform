package com.finaxis.platform.payments.application

import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.payments.application.receipt.Receipt
import com.finaxis.platform.payments.application.receipt.ReceiptPart
import com.finaxis.platform.payments.application.receipt.ReceiptReversal
import com.finaxis.platform.payments.domain.PaymentAuditActions
import java.util.UUID

/**
 * Builds the audit commands of receipts (#573) by the rule of [PaymentAuditCommands]: no amount, no
 * reference of a bank and no typed text, only ids, enumeration names and counts.
 */
object ReceiptAuditCommands {
    /** Money recorded, or held money applied; cash over a counter is an act that matters. */
    fun recorded(
        actorId: UUID,
        receipt: Receipt,
        parts: List<ReceiptPart>,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = receipt.organisationId.toString(),
            action = PaymentAuditActions.RECEIPT_RECORD,
            resourceType = "RECEIPT",
            resourceId = receipt.id.toString(),
            outcome = AuditOutcome.SUCCESS,
            severity = severityOf(receipt),
            branchId = receipt.branchId.toString(),
            metadata =
                buildMap {
                    putAll(factsOf(receipt))
                    receipt.split?.let { put("splitBy", it.name) }
                    put("partCount", parts.size)
                },
        )

    /** An act on a request to undo [receipt], refused when [refusalCode] says why. */
    fun reversal(
        action: String,
        actorId: UUID,
        receipt: Receipt,
        reversal: ReceiptReversal,
        refusalCode: String? = null,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = receipt.organisationId.toString(),
            action = action,
            resourceType = "RECEIPT_REVERSAL",
            resourceId = reversal.id.toString(),
            outcome = if (refusalCode == null) AuditOutcome.SUCCESS else AuditOutcome.DENIED,
            severity = AuditSeverity.HIGH,
            branchId = receipt.branchId.toString(),
            metadata =
                buildMap {
                    putAll(factsOf(receipt))
                    put("receiptId", receipt.id.toString())
                    put("reversalStatus", reversal.status.name)
                    if (reversal.selfApproved) put("selfApproved", true)
                    refusalCode?.let { put("refusalCode", it) }
                },
        )

    private fun severityOf(receipt: Receipt) =
        if (receipt.tillSessionId == null) AuditSeverity.INFO else AuditSeverity.HIGH

    private fun factsOf(receipt: Receipt): Map<String, Any> =
        buildMap {
            put("channel", receipt.channel.name)
            put("status", receipt.status.name)
            receipt.memberId?.let { put("memberId", it.toString()) }
            receipt.settlementAccountId?.let { put("settlementAccountId", it.toString()) }
            receipt.tillSessionId?.let { put("tillSessionId", it.toString()) }
        }

    private const val ACTOR_TYPE_USER = "USER"
}
