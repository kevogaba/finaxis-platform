package com.finaxis.platform.payments.application

import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.payments.application.payout.MemberPayoutAccount
import com.finaxis.platform.payments.application.payout.Payout
import com.finaxis.platform.payments.application.payout.PayoutBatch
import com.finaxis.platform.payments.domain.PaymentAuditActions
import java.util.UUID

/**
 * Builds the audit commands of payouts (#572) by the rule of [PaymentAuditCommands]: no amount, no
 * account or phone number and no typed text, only ids, enumeration names and counts.
 */
object PayoutAuditCommands {
    /**
     * An act on [account], recorded at the member's home branch. It succeeded unless [refusalCode]
     * says why not; it is marked when its proposer approved it (ADR 0066).
     */
    fun account(
        action: String,
        actorId: UUID,
        homeBranchId: UUID,
        account: MemberPayoutAccount,
        refusalCode: String? = null,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = account.organisationId.toString(),
            action = action,
            resourceType = "MEMBER_PAYOUT_ACCOUNT",
            resourceId = account.id.toString(),
            outcome = outcome(refusalCode),
            severity = AuditSeverity.HIGH,
            branchId = homeBranchId.toString(),
            metadata =
                buildMap {
                    put("memberId", account.memberId.toString())
                    put("channel", account.channel.name)
                    put("status", account.status.name)
                    if (account.decision?.selfApproved == true) put("selfApproved", true)
                    refusalCode?.let { put("refusalCode", it) }
                },
        )

    /** A successful act on [payout]. */
    fun payout(
        action: String,
        actorId: UUID,
        payout: Payout,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = payout.organisationId.toString(),
            action = action,
            resourceType = "PAYOUT",
            resourceId = payout.id.toString(),
            outcome = AuditOutcome.SUCCESS,
            severity = if (action in RETURNS) AuditSeverity.HIGH else AuditSeverity.INFO,
            branchId = payout.branchId.toString(),
            metadata =
                buildMap {
                    put("memberId", payout.memberId.toString())
                    put("sourceModule", payout.source.module)
                    put("channel", payout.channel.name)
                    put("status", payout.status.name)
                    payout.batchId?.let { put("payoutBatchId", it.toString()) }
                    payout.failureCode?.let { put("failureCode", it.name) }
                },
        )

    /** An act on [batch], which succeeded unless [refusalCode] says why not. */
    fun batch(
        action: String,
        actorId: UUID,
        batch: PayoutBatch,
        refusalCode: String? = null,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = batch.organisationId.toString(),
            action = action,
            resourceType = "PAYOUT_BATCH",
            resourceId = batch.id.toString(),
            outcome = outcome(refusalCode),
            severity = AuditSeverity.HIGH,
            metadata =
                buildMap {
                    put("settlementAccountId", batch.settlementAccountId.toString())
                    put("payoutCount", batch.payoutCount)
                    put("status", batch.status.name)
                    if (batch.decision?.selfApproved == true) put("selfApproved", true)
                    refusalCode?.let { put("refusalCode", it) }
                },
        )

    private fun outcome(refusalCode: String?) =
        if (refusalCode == null) AuditOutcome.SUCCESS else AuditOutcome.DENIED

    private const val ACTOR_TYPE_USER = "USER"

    /** The acts that give a product its money back. */
    private val RETURNS = setOf(PaymentAuditActions.PAYOUT_CANCEL, PaymentAuditActions.PAYOUT_FAIL)
}
