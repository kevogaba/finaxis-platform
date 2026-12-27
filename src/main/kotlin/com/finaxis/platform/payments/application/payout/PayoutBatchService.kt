package com.finaxis.platform.payments.application.payout

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import com.finaxis.platform.common.transitions.TransitionEventPublisher
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.PayoutAuditCommands
import com.finaxis.platform.payments.application.PayoutBatchSwitch
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.requirePaymentReason
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.PayoutBatchApproved
import com.finaxis.platform.payments.domain.PayoutBatchStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Puts waiting payouts in a batch, which becomes one file, and has a second person approve them
 * (#572, ADR 0067 M4). The approval copies where each member is paid, so a later change redirects
 * nothing, and the payouts are then posted in the background. A batch may hold payouts of every
 * branch, so every act is authorised tenant-wide.
 */
@Service
@Transactional
@Suppress("LongParameterList") // The collaborators of four acts; each is used directly.
class PayoutBatchService(
    private val guard: PaymentPermissionGuard,
    private val batches: PayoutBatchStore,
    private val checks: PayoutBatchChecks,
    private val switches: MakerCheckerSwitches,
    private val secondPerson: PayoutBatchSwitch,
    private val events: TransitionEventPublisher,
    private val auditService: AuditService,
) {
    /**
     * Batches the payouts [payoutIds], or without them the oldest that wait, to be paid out of
     * [settlementAccountId].
     */
    fun prepare(
        actor: PaymentActor,
        settlementAccountId: UUID,
        payoutIds: Set<UUID>?,
    ): PayoutBatch {
        require(actor, PaymentPermissions.PAYOUT_PREPARE)
        val paying = checks.payingAccount(actor.organisationId, settlementAccountId)
        checks.requirePostable(paying.account)
        val payable =
            batches.lockPayable(actor.organisationId, paying.channel, payoutIds, MAX_PAYOUTS)
        if (payable.isEmpty() || (payoutIds != null && payable.size != payoutIds.size)) {
            conflict(
                PaymentErrors.BATCH_NOTHING_TO_PAY,
                "A payout is batched while it waits, is paid the way this account pays, and its " +
                    "member has an approved account; none was found, or one of those stated " +
                    "is not such a payout.",
            )
        }
        val pending =
            batches.insert(paying.account, paying.fileProfileId, payable, actor.actorId)
        audit(PaymentAuditActions.PAYOUT_BATCH_PREPARE, actor, pending)
        return pending
    }

    /** Approves a batch, whose payouts are then posted. */
    fun approve(
        actor: PaymentActor,
        batchId: UUID,
    ): PayoutBatch {
        val act = PaymentAuditActions.PAYOUT_BATCH_APPROVE
        val pending = lockPending(actor, batchId, PaymentPermissions.PAYOUT_APPROVE)
        if (pending.proposedBy == actor.actorId &&
            switches.requiresSecondPerson(actor.organisationId, secondPerson)
        ) {
            denySelfDecision(act, actor, pending)
        }
        val paying = checks.payingAccount(actor.organisationId, pending.settlementAccountId)
        checks.requirePostable(paying.account)
        val lines =
            batches.approvePayouts(pending, actor.actorId)
                ?: conflict(
                    PaymentErrors.PAYOUT_ACCOUNT_MISSING,
                    "A member in the batch no longer has an approved account of this channel.",
                )
        checks.requireWritable(pending, lines)
        val approved =
            batches.decide(pending, PayoutBatchStatus.APPROVED, actor.actorId, null)
        events.publish(PayoutBatchApproved(approved.organisationId, approved.id))
        audit(act, actor, approved)
        return approved
    }

    /** Rejects a batch with a reason; never its proposer. Its payouts wait again. */
    fun reject(
        actor: PaymentActor,
        batchId: UUID,
        reason: String?,
    ): PayoutBatch {
        val act = PaymentAuditActions.PAYOUT_BATCH_REJECT
        val pending = lockPending(actor, batchId, PaymentPermissions.PAYOUT_APPROVE)
        val stated = requirePaymentReason(reason)
        if (pending.proposedBy == actor.actorId) denySelfDecision(act, actor, pending)
        return release(act, actor, pending, PayoutBatchStatus.REJECTED, stated)
    }

    /** Takes a batch back for its proposer. Its payouts wait again. */
    fun withdraw(
        actor: PaymentActor,
        batchId: UUID,
    ): PayoutBatch {
        val act = PaymentAuditActions.PAYOUT_BATCH_WITHDRAW
        val pending = lockPending(actor, batchId, PaymentPermissions.PAYOUT_PREPARE)
        if (pending.proposedBy != actor.actorId) {
            deny(
                act,
                actor,
                pending,
                PaymentErrors.BATCH_NOT_PROPOSER to
                    "Only the person who prepared this batch may withdraw it.",
            )
        }
        return release(act, actor, pending, PayoutBatchStatus.WITHDRAWN, null)
    }

    private fun release(
        action: String,
        actor: PaymentActor,
        pending: PayoutBatch,
        to: PayoutBatchStatus,
        reason: String?,
    ): PayoutBatch {
        batches.releasePayouts(pending, actor.actorId)
        val after = batches.decide(pending, to, actor.actorId, reason)
        audit(action, actor, after)
        return after
    }

    private fun lockPending(
        actor: PaymentActor,
        batchId: UUID,
        permission: String,
    ): PayoutBatch {
        require(actor, permission)
        val batch =
            batches.find(actor.organisationId, batchId, forUpdate = true)
                ?: throw ResourceNotFoundException()
        if (batch.status != PayoutBatchStatus.PENDING) {
            conflict(PaymentErrors.BATCH_STATE, "The batch is not PENDING.")
        }
        return batch
    }

    private fun require(
        actor: PaymentActor,
        permission: String,
    ) = guard.requireTenantPermission(actor.actorId, actor.organisationId, permission)

    private fun audit(
        action: String,
        actor: PaymentActor,
        batch: PayoutBatch,
    ) = auditService.record(PayoutAuditCommands.batch(action, actor.actorId, batch))

    private fun denySelfDecision(
        action: String,
        actor: PaymentActor,
        batch: PayoutBatch,
    ): Nothing =
        deny(
            action,
            actor,
            batch,
            PaymentErrors.BATCH_SELF_DECISION to
                "The person who prepared this batch may not decide on it.",
        )

    /** Records the refusal `DENIED` in its own transaction, then raises the 403. */
    private fun deny(
        action: String,
        actor: PaymentActor,
        batch: PayoutBatch,
        refusal: Pair<String, String>,
    ): Nothing {
        val (code, detail) = refusal
        auditService.recordIndependently(
            PayoutAuditCommands.batch(action, actor.actorId, batch, refusalCode = code),
        )
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }

    private companion object {
        /** What one approval and one file hold. */
        const val MAX_PAYOUTS = 2_000
    }
}
