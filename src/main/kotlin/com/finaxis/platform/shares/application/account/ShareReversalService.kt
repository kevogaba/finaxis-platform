package com.finaxis.platform.shares.application.account

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.shares.ShareBranchVisibility
import com.finaxis.platform.shares.SharePermissionGuard
import com.finaxis.platform.shares.application.ShareApprovalAct
import com.finaxis.platform.shares.application.ShareApprovalControls
import com.finaxis.platform.shares.application.ShareAuditCommands
import com.finaxis.platform.shares.application.conflict
import com.finaxis.platform.shares.application.query.ShareActor
import com.finaxis.platform.shares.application.requireShareReason
import com.finaxis.platform.shares.application.unseen
import com.finaxis.platform.shares.domain.ShareAuditActions
import com.finaxis.platform.shares.domain.SharePermissions
import com.finaxis.platform.shares.domain.ShareRequestStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Reversals of share movements (ADR 0064 S19). While the tenant keeps the second person on (the
 * default), one person asks and another approves; while it is off, asking reverses at once and the
 * row and its audit say that one person did both. Either way accounting refuses a reversal by the
 * person who posted the movement, asks for `journal.reverse` and applies the amount limit.
 *
 * Every act needs `share_movement.reverse` at the account's branch and joins the posting
 * transaction of its caller. Locks: the member, the request, the organisation, the share total,
 * the account.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
@Suppress("LongParameterList") // The collaborators of four acts; each is used directly.
class ShareReversalService(
    private val guard: SharePermissionGuard,
    private val members: ShareMembers,
    private val reader: ShareAccountReader,
    private val reversals: ShareReversalStore,
    private val movements: ShareMovementService,
    private val controls: ShareApprovalControls,
    private val auditService: AuditService,
) {
    /** Asks to reverse [movementId], and reverses it at once unless a second person must agree. */
    fun request(
        actor: ShareActor,
        movementId: UUID,
        reason: String?,
    ): ShareReversal {
        val stated = requireShareReason(reason)
        val visibility = visibility(actor)
        val organisation = actor.organisationId
        val movement = reader.movement(organisation, movementId) ?: throw unseen(visibility)
        val account =
            reader.account(organisation, movement.shareAccountId, visibility.restriction)
                ?: throw unseen(visibility)
        if (movement.sourceReference.startsWith(ShareMovementService.RECEIPT_REFERENCE)) {
            conflict(
                ShareAccountErrors.PAID_THROUGH_RECEIPT,
                "This payment came through a receipt; undo the receipt.",
            )
        }
        members.lock(organisation, account.memberId, visibility)
        val waits = secondPerson(organisation)
        val locked = movements.lockForReversal(account, movement, actor.actorId)
        if (reversals.hasPending(organisation, movementId)) {
            conflict(
                ShareAccountErrors.REVERSAL_PENDING_EXISTS,
                "A reversal of this movement already awaits a decision.",
            )
        }
        val pending = reversals.insert(organisation, movementId, actor.actorId, stated)
        if (waits) {
            audit(ShareAuditActions.REVERSAL_REQUEST, actor, pending)
            return pending
        }
        movements.reverse(locked, movement, stated, actor.actorId)
        return decide(
            ShareAuditActions.REVERSAL_APPROVE,
            actor,
            pending,
            ShareRequestStatus.APPROVED,
        )
    }

    /**
     * Approves [reversalId] and reverses its movement. The person who asked may approve only while
     * the tenant has switched the second person off, which the row and its audit then say.
     */
    fun approve(
        actor: ShareActor,
        reversalId: UUID,
    ): ShareReversal {
        val pending = lockPending(actor, reversalId)
        val organisation = actor.organisationId
        if (pending.proposedBy == actor.actorId && secondPerson(organisation)) {
            denySelfDecision(ShareAuditActions.REVERSAL_APPROVE, actor, pending)
        }
        val movement = checkNotNull(reader.movement(organisation, pending.shareMovementId))
        val account = checkNotNull(reader.account(organisation, pending.shareAccountId, null))
        val locked = movements.lockForReversal(account, movement, actor.actorId)
        movements.reverse(locked, movement, pending.requestReason, actor.actorId)
        return decide(
            ShareAuditActions.REVERSAL_APPROVE,
            actor,
            pending,
            ShareRequestStatus.APPROVED,
        )
    }

    /** Rejects [reversalId] with a reason; never the person who asked, who withdraws. */
    fun reject(
        actor: ShareActor,
        reversalId: UUID,
        reason: String?,
    ): ShareReversal {
        val stated = requireShareReason(reason)
        val pending = lockPending(actor, reversalId)
        if (pending.proposedBy == actor.actorId) {
            denySelfDecision(ShareAuditActions.REVERSAL_REJECT, actor, pending)
        }
        return decide(
            ShareAuditActions.REVERSAL_REJECT,
            actor,
            pending,
            ShareRequestStatus.REJECTED,
            stated,
        )
    }

    /** Withdraws [reversalId] for the person who asked. */
    fun withdraw(
        actor: ShareActor,
        reversalId: UUID,
    ): ShareReversal {
        val pending = lockPending(actor, reversalId)
        if (pending.proposedBy != actor.actorId) {
            deny(
                ShareAuditActions.REVERSAL_WITHDRAW,
                actor,
                pending,
                ShareAccountErrors.REVERSAL_NOT_PROPOSER,
                "Only the person who asked may withdraw this reversal.",
            )
        }
        return decide(
            ShareAuditActions.REVERSAL_WITHDRAW,
            actor,
            pending,
            ShareRequestStatus.WITHDRAWN,
        )
    }

    /** Reads the request to learn its member, locks the member, then locks and reads it again. */
    private fun lockPending(
        actor: ShareActor,
        reversalId: UUID,
    ): ShareReversal {
        val visibility = visibility(actor)
        val seen =
            reversals
                .find(actor.organisationId, reversalId)
                ?.takeIf { visibility.covers(it.branchId) }
                ?: throw unseen(visibility)
        members.lock(actor.organisationId, seen.memberId, visibility)
        val locked = checkNotNull(reversals.lock(actor.organisationId, reversalId))
        if (locked.status != ShareRequestStatus.PENDING) {
            conflict(ShareAccountErrors.REVERSAL_NOT_PENDING, "The reversal is not pending.")
        }
        return locked
    }

    private fun visibility(actor: ShareActor): ShareBranchVisibility =
        guard.mutationBranchVisibility(
            actor.actorId,
            actor.organisationId,
            SharePermissions.MOVEMENT_REVERSE,
        )

    private fun secondPerson(organisationId: UUID): Boolean =
        controls.requiresSecondPerson(organisationId, ShareApprovalAct.MOVEMENT_REVERSAL)

    private fun decide(
        action: String,
        actor: ShareActor,
        pending: ShareReversal,
        to: ShareRequestStatus,
        reason: String? = null,
    ): ShareReversal {
        check(reversals.decide(pending, to, actor.actorId, reason)) {
            "The locked pending reversal was not decided."
        }
        val after = checkNotNull(reversals.find(pending.organisationId, pending.id))
        audit(action, actor, after)
        return after
    }

    private fun audit(
        action: String,
        actor: ShareActor,
        reversal: ShareReversal,
    ) = auditService.record(ShareAuditCommands.reversal(action, actor.actorId, reversal))

    private fun denySelfDecision(
        action: String,
        actor: ShareActor,
        reversal: ShareReversal,
    ): Nothing =
        deny(
            action,
            actor,
            reversal,
            ShareAccountErrors.REVERSAL_SELF_DECISION,
            "The person who asked may not decide this reversal.",
        )

    /** Records the refusal `DENIED` in its own transaction, then raises the 403. */
    private fun deny(
        action: String,
        actor: ShareActor,
        reversal: ShareReversal,
        code: String,
        detail: String,
    ): Nothing {
        auditService.recordIndependently(
            ShareAuditCommands.reversal(action, actor.actorId, reversal, refusalCode = code),
        )
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }
}
