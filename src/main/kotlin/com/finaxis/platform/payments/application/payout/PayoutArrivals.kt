package com.finaxis.platform.payments.application.payout

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.payments.PaymentTenantLookup
import com.finaxis.platform.payments.application.ChequeAuditCommands
import com.finaxis.platform.payments.application.PayoutAuditCommands
import com.finaxis.platform.payments.application.cheque.ChequeStore
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.PayoutBatchStatus
import com.finaxis.platform.payments.domain.PayoutStatus
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Confirms the payouts that a statement shows (#579), in the name of whoever imported the statement
 * or settled the exception. It checks no permission: its callers did.
 *
 * Locks: the batch, then the payout, as [PayoutService] does, then its cheque.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class PayoutArrivals(
    private val payouts: PayoutStore,
    private val batches: PayoutBatchStore,
    private val cheques: ChequeStore,
    private val tenants: PaymentTenantLookup,
    private val auditService: AuditService,
) {
    /** Confirms the payout if it is still under way, under the bank's own [reference]. */
    fun arrived(
        organisationId: UUID,
        payoutId: UUID,
        reference: String?,
        actorId: UUID,
    ) {
        val found = checkNotNull(payouts.find(organisationId, payoutId)) { "Unknown payout." }
        val batch = found.batchId?.let { batches.find(organisationId, it, forUpdate = true) }
        confirm(organisationId, payoutId, reference, actorId)
        batch?.let { settle(it, actorId) }
    }

    /** Confirms every payout of a file whose money left as one amount. */
    fun fileTaken(
        organisationId: UUID,
        batchId: UUID,
        actorId: UUID,
    ) {
        val batch = checkNotNull(batches.find(organisationId, batchId, forUpdate = true))
        batches.payoutIds(batch, PayoutStatus.ISSUED).forEach {
            confirm(organisationId, it, null, actorId)
        }
        settle(batch, actorId)
    }

    private fun confirm(
        organisationId: UUID,
        payoutId: UUID,
        reference: String?,
        actorId: UUID,
    ) {
        val payout = checkNotNull(payouts.find(organisationId, payoutId, forUpdate = true))
        if (payout.status != PayoutStatus.ISSUED) return
        val confirmed =
            payouts.markConfirmed(payout, reference ?: payout.externalReference, actorId)
        auditService.record(
            PayoutAuditCommands.payout(PaymentAuditActions.PAYOUT_CONFIRM, actorId, confirmed),
        )
        if (payout.channel == PayoutChannel.CHEQUE) present(confirmed, actorId)
    }

    /** The bank paid the cheque that was drawn for [payout]. */
    private fun present(
        payout: Payout,
        actorId: UUID,
    ) {
        val organisation = payout.organisationId
        val drawn = checkNotNull(cheques.findIssued(organisation, payout.id))
        val cheque = checkNotNull(cheques.find(organisation, drawn.id, forUpdate = true))
        val today = checkNotNull(tenants.currentBusinessDate(organisation))
        val presented = cheques.present(cheque, today, actorId)
        auditService.record(
            ChequeAuditCommands.act(PaymentAuditActions.CHEQUE_PRESENT, actorId, presented),
        )
    }

    private fun settle(
        batch: PayoutBatch,
        actorId: UUID,
    ) {
        if (batch.status == PayoutBatchStatus.EXPORTED) batches.settleIfOver(batch, actorId)
    }
}
