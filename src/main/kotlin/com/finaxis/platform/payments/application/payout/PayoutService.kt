package com.finaxis.platform.payments.application.payout

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.payments.NOMINEE_CHANNELS
import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.PayoutAuditCommands
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.invalid
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.requirePaymentReason
import com.finaxis.platform.payments.application.unseen
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.PayoutBatchStatus
import com.finaxis.platform.payments.domain.PayoutFailureCode
import com.finaxis.platform.payments.domain.PayoutStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * What happens to one payout (#572, ADR 0067 M4, M7): choosing how it is paid, calling it off, and
 * recording whether it arrived. Every act is authorised at the payout's own branch.
 *
 * Locks: the member where the product gets its money back, then the batch, then the payout.
 */
@Service
class PayoutService(
    private val guard: PaymentPermissionGuard,
    private val payouts: PayoutStore,
    private val batches: PayoutBatchStore,
    private val members: PayoutMembers,
    private val returns: PayoutReturns,
    private val auditService: AuditService,
) {
    /** Changes how a waiting payout is paid. [rowVersion] is the one the caller read. */
    @Transactional
    fun chooseChannel(
        actor: PaymentActor,
        payoutId: UUID,
        channel: PayoutChannel,
        rowVersion: Long,
    ): Payout {
        find(actor, payoutId, PaymentPermissions.PAYOUT_PREPARE)
        val waiting = lockWaiting(actor, payoutId)
        if (waiting.rowVersion != rowVersion) {
            conflict(PaymentErrors.PAYOUT_STALE, "The payout changed since it was read.")
        }
        if (waiting.nominee != null && channel !in NOMINEE_CHANNELS) {
            conflict(
                PaymentErrors.PAYOUT_NOMINEE_CHANNEL,
                "A nominee is paid in cash or by cheque.",
            )
        }
        if (!returns.allows(waiting, channel)) {
            conflict(
                PaymentErrors.PAYOUT_CHANNEL_NOT_ALLOWED,
                "What this payout is for is never paid that way.",
            )
        }
        val after = payouts.chooseChannel(waiting, channel, actor.actorId)
        audit(PaymentAuditActions.PAYOUT_CHANNEL, actor, after)
        return after
    }

    /**
     * Calls a payout that waits, or one in cash or by cheque that is approved, off with a reason.
     * Its product takes the money back in the same posting transaction, so the member is owed it
     * again.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun cancel(
        actor: PaymentActor,
        payoutId: UUID,
        reason: String?,
    ): Payout {
        val found = find(actor, payoutId, PaymentPermissions.PAYOUT_APPROVE)
        val stated = requirePaymentReason(reason)
        members.hold(actor.organisationId, found.memberId)
        val cancelled =
            payouts.cancel(lockUnpaid(actor, payoutId), stated, actor.actorId)
        returns.toSource(cancelled, actor.actorId)
        audit(PaymentAuditActions.PAYOUT_CANCEL, actor, cancelled)
        return cancelled
    }

    /** Records that a payout of an exported batch arrived, with the bank's reference if known. */
    @Transactional
    fun confirm(
        actor: PaymentActor,
        payoutId: UUID,
        externalReference: String?,
    ): Payout {
        val found = find(actor, payoutId, PaymentPermissions.PAYOUT_PREPARE)
        if (externalReference != null &&
            (externalReference.isBlank() || externalReference.length > MAX_REFERENCE)
        ) {
            invalid(
                PaymentErrors.PAYOUT_REFERENCE_INVALID,
                "A reference is 1 to $MAX_REFERENCE characters.",
            )
        }
        val batch = lockBatch(found)
        val issued = lockIssued(actor, payoutId)
        if (batch != null && batch.status != PayoutBatchStatus.EXPORTED) {
            conflict(PaymentErrors.BATCH_STATE, "The file of the batch was not made.")
        }
        val confirmed = payouts.markConfirmed(issued, externalReference?.trim(), actor.actorId)
        batch?.let { batches.settleIfOver(it, actor.actorId) }
        audit(PaymentAuditActions.PAYOUT_CONFIRM, actor, confirmed)
        return confirmed
    }

    /**
     * Records that a payout did not arrive. What was posted when it was issued is reversed and its
     * product takes the money back, all in one posting transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun fail(
        actor: PaymentActor,
        payoutId: UUID,
        failureCode: PayoutFailureCode,
    ): Payout {
        val found = find(actor, payoutId, PaymentPermissions.PAYOUT_PREPARE)
        members.hold(actor.organisationId, found.memberId)
        val batch = lockBatch(found)
        val issued = lockIssued(actor, payoutId)
        val failed = payouts.markFailed(issued, failureCode, actor.actorId)
        returns.reverseIssue(failed, actor.actorId)
        returns.toSource(failed, actor.actorId)
        batch?.let { batches.settleIfOver(it, actor.actorId) }
        audit(PaymentAuditActions.PAYOUT_FAIL, actor, failed)
        return failed
    }

    /** The payout as it is, unlocked, once the caller may do this to it. */
    private fun find(
        actor: PaymentActor,
        payoutId: UUID,
        permission: String,
    ): Payout {
        val visibility =
            guard.mutationBranchVisibility(actor.actorId, actor.organisationId, permission)
        return payouts
            .find(actor.organisationId, payoutId)
            ?.takeIf { visibility.covers(it.branchId) }
            ?: throw unseen(visibility)
    }

    /** A payout's batch never changes once it is approved, so reading it unlocked is enough. */
    private fun lockBatch(payout: Payout): PayoutBatch? =
        payout.batchId?.let { batches.find(payout.organisationId, it, forUpdate = true) }

    private fun lockWaiting(
        actor: PaymentActor,
        payoutId: UUID,
    ): Payout = lock(actor, payoutId, PayoutStatus.PENDING).also(::requireNoBatch)

    private fun lockUnpaid(
        actor: PaymentActor,
        payoutId: UUID,
    ): Payout =
        lock(actor, payoutId, PayoutStatus.PENDING, PayoutStatus.APPROVED).also(::requireNoBatch)

    private fun requireNoBatch(payout: Payout) {
        if (payout.batchId != null) {
            conflict(PaymentErrors.PAYOUT_STATE, "The payout is in a batch.")
        }
    }

    private fun lockIssued(
        actor: PaymentActor,
        payoutId: UUID,
    ): Payout {
        val payout = lock(actor, payoutId, PayoutStatus.ISSUED)
        if (payout.channel == PayoutChannel.CHEQUE) {
            conflict(
                PaymentErrors.PAYOUT_STATE,
                "The cheque of this payout is presented or cancelled instead.",
            )
        }
        return payout
    }

    private fun lock(
        actor: PaymentActor,
        payoutId: UUID,
        vararg statuses: PayoutStatus,
    ): Payout {
        val payout =
            checkNotNull(payouts.find(actor.organisationId, payoutId, forUpdate = true)) {
                "A payout is never deleted."
            }
        if (payout.status !in statuses) {
            conflict(PaymentErrors.PAYOUT_STATE, "The payout is ${payout.status}.")
        }
        return payout
    }

    private fun audit(
        action: String,
        actor: PaymentActor,
        payout: Payout,
    ) = auditService.record(PayoutAuditCommands.payout(action, actor.actorId, payout))

    private companion object {
        const val MAX_REFERENCE = 100
    }
}
