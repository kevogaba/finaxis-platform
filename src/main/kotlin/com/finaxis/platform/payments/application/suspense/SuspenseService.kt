package com.finaxis.platform.payments.application.suspense

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.SuspenseAuditCommands
import com.finaxis.platform.payments.application.SuspenseResolutionSwitch
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.receipt.Receipt
import com.finaxis.platform.payments.application.receipt.ReceiptChecks
import com.finaxis.platform.payments.application.receipt.ReceiptStore
import com.finaxis.platform.payments.application.requirePaymentReason
import com.finaxis.platform.payments.application.unseen
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.SuspenseResolutionStatus
import com.finaxis.platform.payments.domain.SuspenseStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** A resolution with the item and the receipt it is about, all held. */
private data class HeldSuspense(
    val receipt: Receipt,
    val item: SuspenseItem,
)

/**
 * Says whose unidentified money it is, or that the bank or provider sent it back, and decides that
 * (#577, ADR 0067 M8). Another person approves, unless the tenant switched that off (ADR 0066).
 *
 * Every act is authorised at the branch that received the money and joins the route's posting
 * transaction.
 *
 * Locks: the member, the receipt, the item, the resolution, the business date, then what each
 * product locks.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
@Suppress("LongParameterList") // The collaborators of four acts; each is used directly.
class SuspenseService(
    private val guard: PaymentPermissionGuard,
    private val checks: ReceiptChecks,
    private val receipts: ReceiptStore,
    private val items: SuspenseItemStore,
    private val resolutions: SuspenseResolutionStore,
    private val settling: SuspenseSettling,
    private val switches: MakerCheckerSwitches,
    private val secondPerson: SuspenseResolutionSwitch,
    private val auditService: AuditService,
) {
    /** Asks for the money of [itemId] to be settled as [claim] says. */
    fun request(
        actor: PaymentActor,
        itemId: UUID,
        claim: SuspenseClaim,
    ): SuspenseResolution {
        val held = lock(actor, itemId, claim, PaymentPermissions.SUSPENSE_RESOLVE)
        requirePaymentReason(claim.reason)
        requireOpen(held.item)
        if (resolutions.isWaitingFor(held.item)) {
            conflict(PaymentErrors.SUSPENSE_WAITING, "Settling this money already waits.")
        }
        val stated = settling.checked(held.receipt, claim, actor)
        val pending = resolutions.insert(held.item, stated, actor.actorId)
        audit(PaymentAuditActions.SUSPENSE_REQUEST, actor, held.item, pending)
        return pending
    }

    /** Approves a resolution, which settles the money in the same transaction. */
    fun approve(
        actor: PaymentActor,
        resolutionId: UUID,
    ): SuspenseResolution {
        val act = PaymentAuditActions.SUSPENSE_APPROVE
        val (held, pending) = lockPending(actor, resolutionId, PaymentPermissions.SUSPENSE_APPROVE)
        if (pending.requestedBy == actor.actorId &&
            switches.requiresSecondPerson(actor.organisationId, secondPerson)
        ) {
            denySelfDecision(act, actor, held.item, pending)
        }
        requireOpen(held.item)
        val settled = settling.settle(held.receipt, held.item, pending.claim, actor)
        val approved =
            resolutions.decide(pending, SuspenseResolutionStatus.APPROVED, null, actor.actorId)
        audit(act, actor, settled, approved)
        return approved
    }

    /** Rejects a resolution with a reason; never the person who asked, who withdraws. */
    fun reject(
        actor: PaymentActor,
        resolutionId: UUID,
        reason: String?,
    ): SuspenseResolution {
        val act = PaymentAuditActions.SUSPENSE_REJECT
        val (held, pending) = lockPending(actor, resolutionId, PaymentPermissions.SUSPENSE_APPROVE)
        val stated = requirePaymentReason(reason)
        if (pending.requestedBy == actor.actorId) {
            denySelfDecision(act, actor, held.item, pending)
        }
        val rejected =
            resolutions.decide(pending, SuspenseResolutionStatus.REJECTED, stated, actor.actorId)
        audit(act, actor, held.item, rejected)
        return rejected
    }

    /** Takes a resolution back for the person who asked. */
    fun withdraw(
        actor: PaymentActor,
        resolutionId: UUID,
    ): SuspenseResolution {
        val act = PaymentAuditActions.SUSPENSE_WITHDRAW
        val (held, pending) = lockPending(actor, resolutionId, PaymentPermissions.SUSPENSE_RESOLVE)
        if (pending.requestedBy != actor.actorId) {
            deny(
                act,
                actor,
                held.item,
                pending,
                PaymentErrors.SUSPENSE_NOT_REQUESTER to
                    "Only the person who asked may withdraw this request.",
            )
        }
        val withdrawn =
            resolutions.decide(pending, SuspenseResolutionStatus.WITHDRAWN, null, actor.actorId)
        audit(act, actor, held.item, withdrawn)
        return withdrawn
    }

    private fun requireOpen(item: SuspenseItem) {
        if (item.status != SuspenseStatus.OPEN) {
            conflict(PaymentErrors.SUSPENSE_STATE, "This money was settled already.")
        }
    }

    private fun lockPending(
        actor: PaymentActor,
        resolutionId: UUID,
        permission: String,
    ): Pair<HeldSuspense, SuspenseResolution> {
        val visibility = visibility(actor, permission)
        val seen =
            resolutions.find(actor.organisationId, resolutionId) ?: throw unseen(visibility)
        val held = lock(actor, seen.itemId, seen.claim, permission)
        val resolution =
            checkNotNull(resolutions.find(actor.organisationId, resolutionId, forUpdate = true))
        if (resolution.status != SuspenseResolutionStatus.PENDING) {
            conflict(PaymentErrors.SUSPENSE_NOT_PENDING, "The request is not pending.")
        }
        return held to resolution
    }

    /** The money where [actor] may act on it, the member of [claim] held first (M19). */
    private fun lock(
        actor: PaymentActor,
        itemId: UUID,
        claim: SuspenseClaim,
        permission: String,
    ): HeldSuspense {
        val organisation = actor.organisationId
        val visibility = visibility(actor, permission)
        val seen =
            items.find(organisation, itemId)?.takeIf { visibility.covers(it.branchId) }
                ?: throw unseen(visibility)
        claim.memberId?.let { checks.holdMember(actor, it) }
        val receipt = checkNotNull(receipts.find(organisation, seen.receiptId, forUpdate = true))
        return HeldSuspense(
            receipt,
            checkNotNull(items.find(organisation, itemId, forUpdate = true)),
        )
    }

    private fun visibility(
        actor: PaymentActor,
        permission: String,
    ) = guard.mutationBranchVisibility(actor.actorId, actor.organisationId, permission)

    private fun audit(
        action: String,
        actor: PaymentActor,
        item: SuspenseItem,
        resolution: SuspenseResolution,
    ) = auditService.record(
        SuspenseAuditCommands.resolution(action, actor.actorId, item, resolution),
    )

    private fun denySelfDecision(
        action: String,
        actor: PaymentActor,
        item: SuspenseItem,
        resolution: SuspenseResolution,
    ): Nothing =
        deny(
            action,
            actor,
            item,
            resolution,
            PaymentErrors.SUSPENSE_SELF_DECISION to
                "The person who asked may not decide on this request.",
        )

    /** Records the refusal `DENIED` in its own transaction, then raises the 403. */
    private fun deny(
        action: String,
        actor: PaymentActor,
        item: SuspenseItem,
        resolution: SuspenseResolution,
        refusal: Pair<String, String>,
    ): Nothing {
        val (code, detail) = refusal
        auditService.recordIndependently(
            SuspenseAuditCommands.resolution(
                action,
                actor.actorId,
                item,
                resolution,
                refusalCode = code,
            ),
        )
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }
}
