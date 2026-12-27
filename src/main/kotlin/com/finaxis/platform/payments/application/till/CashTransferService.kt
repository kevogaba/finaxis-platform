package com.finaxis.platform.payments.application.till

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.authority.AuthorityLimitOutcome
import com.finaxis.platform.common.authority.AuthorityLimitQuery
import com.finaxis.platform.common.authority.AuthorityLimits
import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.CashTransferSwitch
import com.finaxis.platform.payments.application.PaymentAuditCommands
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.requirePaymentReason
import com.finaxis.platform.payments.application.unseen
import com.finaxis.platform.payments.domain.CashTransferStatus
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.PaymentPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Asking for cash to move between tills and the vault, and deciding it (#570, ADR 0067 M10). The
 * person who holds the source asks; another approves, within their own authority limit, unless the
 * tenant switched the second person off (ADR 0066). Nothing moves until it is received
 * ([CashTransferReceiving]). Every act is authorised at the source's branch.
 *
 * Locks: the transfer, the sessions, the tills.
 */
@Service
@Transactional
@Suppress("LongParameterList") // The collaborators of five acts; each is used directly.
class CashTransferService(
    private val guard: PaymentPermissionGuard,
    private val tills: TillStore,
    private val transfers: CashTransferStore,
    private val ends: CashTransferEnds,
    private val limits: AuthorityLimits,
    private val switches: MakerCheckerSwitches,
    private val secondPerson: CashTransferSwitch,
    private val auditService: AuditService,
) {
    /** Asks to move cash out of the till the caller holds. */
    fun request(
        actor: PaymentActor,
        transfer: NewCashTransfer,
    ): CashTransfer {
        val organisation = actor.organisationId
        val visibility = visibility(actor, PaymentPermissions.TRANSFER_REQUEST)
        val source = tills.find(organisation, transfer.fromTillId)
        if (source == null || !visibility.covers(source.branchId)) throw unseen(visibility)
        transfer.reason?.let(::requirePaymentReason)
        val (from) = ends.lockForDecision(organisation, transfer)
        if (from.session.tellerUserId != actor.actorId) {
            throw ForbiddenOperationException(
                code = PaymentErrors.SESSION_NOT_TELLER,
                safeDetail = "Only the person who holds the till may send its cash.",
            )
        }
        ends.requireOpenDay(organisation)
        val pending = transfers.insert(organisation, transfer, actor.actorId)
        audit(PaymentAuditActions.TRANSFER_REQUEST, actor, from.till, pending)
        return pending
    }

    /** Approves a transfer, which may then be received. */
    fun approve(
        actor: PaymentActor,
        transferId: UUID,
    ): CashTransfer {
        val act = PaymentAuditActions.TRANSFER_APPROVE
        val (pending, from) = lockPending(actor, transferId, PaymentPermissions.TRANSFER_APPROVE)
        if (pending.requestedBy == actor.actorId &&
            switches.requiresSecondPerson(actor.organisationId, secondPerson)
        ) {
            denySelfDecision(act, actor, from, pending)
        }
        ends.lockForDecision(
            actor.organisationId,
            pending.run { NewCashTransfer(fromTillId, toTillId, amount, requestReason) },
        )
        val authority =
            limits.check(
                AuthorityLimitQuery(
                    organisationId = actor.organisationId,
                    actorId = actor.actorId,
                    branchId = from.branchId,
                    operationClass = AuthorityOperationClass.CASH_TRANSFER,
                    amount = pending.amount,
                    currencyCode = pending.currencyCode,
                ),
            )
        if (authority == AuthorityLimitOutcome.OVER) {
            deny(
                act,
                actor,
                from,
                pending,
                PaymentErrors.AUTHORITY_LIMIT to
                    "The amount is above your authority limit for this act.",
            )
        }
        val after = transfers.decide(pending, CashTransferStatus.APPROVED, actor.actorId, null)
        audit(act, actor, from, after)
        return after
    }

    /** Rejects a transfer with a reason; never the person who asked, who withdraws. */
    fun reject(
        actor: PaymentActor,
        transferId: UUID,
        reason: String?,
    ): CashTransfer {
        val act = PaymentAuditActions.TRANSFER_REJECT
        val (pending, from) = lockPending(actor, transferId, PaymentPermissions.TRANSFER_APPROVE)
        val stated = requirePaymentReason(reason)
        if (pending.requestedBy == actor.actorId) denySelfDecision(act, actor, from, pending)
        val after = transfers.decide(pending, CashTransferStatus.REJECTED, actor.actorId, stated)
        audit(act, actor, from, after)
        return after
    }

    /** Takes a transfer back for the person who asked. */
    fun withdraw(
        actor: PaymentActor,
        transferId: UUID,
    ): CashTransfer {
        val act = PaymentAuditActions.TRANSFER_WITHDRAW
        val (pending, from) = lockPending(actor, transferId, PaymentPermissions.TRANSFER_REQUEST)
        if (pending.requestedBy != actor.actorId) {
            deny(
                act,
                actor,
                from,
                pending,
                PaymentErrors.TRANSFER_NOT_REQUESTER to
                    "Only the person who asked may withdraw this transfer.",
            )
        }
        val after = transfers.decide(pending, CashTransferStatus.WITHDRAWN, actor.actorId, null)
        audit(act, actor, from, after)
        return after
    }

    /** Calls an approved transfer off before it is received, with a reason. */
    fun cancel(
        actor: PaymentActor,
        transferId: UUID,
        reason: String?,
    ): CashTransfer {
        val (approved, from) = lock(actor, transferId, PaymentPermissions.TRANSFER_APPROVE)
        val stated = requirePaymentReason(reason)
        if (approved.status != CashTransferStatus.APPROVED) {
            conflict(PaymentErrors.TRANSFER_NOT_APPROVED, "The transfer is not approved.")
        }
        val after = transfers.cancel(approved, stated, actor.actorId)
        audit(PaymentAuditActions.TRANSFER_CANCEL, actor, from, after)
        return after
    }

    private fun lockPending(
        actor: PaymentActor,
        transferId: UUID,
        permission: String,
    ): Pair<CashTransfer, Till> =
        lock(actor, transferId, permission).also { (transfer) ->
            if (transfer.status != CashTransferStatus.PENDING) {
                conflict(PaymentErrors.TRANSFER_NOT_PENDING, "The transfer is not pending.")
            }
        }

    private fun lock(
        actor: PaymentActor,
        transferId: UUID,
        permission: String,
    ): Pair<CashTransfer, Till> {
        val visibility = visibility(actor, permission)
        val transfer =
            transfers.lock(actor.organisationId, transferId) ?: throw unseen(visibility)
        val from = checkNotNull(tills.find(actor.organisationId, transfer.fromTillId))
        if (!visibility.covers(from.branchId)) throw unseen(visibility)
        return transfer to from
    }

    private fun visibility(
        actor: PaymentActor,
        permission: String,
    ) = guard.mutationBranchVisibility(actor.actorId, actor.organisationId, permission)

    private fun audit(
        action: String,
        actor: PaymentActor,
        from: Till,
        transfer: CashTransfer,
    ) = auditService.record(PaymentAuditCommands.transfer(action, actor.actorId, from, transfer))

    private fun denySelfDecision(
        action: String,
        actor: PaymentActor,
        from: Till,
        transfer: CashTransfer,
    ): Nothing =
        deny(
            action,
            actor,
            from,
            transfer,
            PaymentErrors.TRANSFER_SELF_DECISION to
                "The person who asked may not decide this transfer.",
        )

    /** Records the refusal `DENIED` in its own transaction, then raises the 403. */
    private fun deny(
        action: String,
        actor: PaymentActor,
        from: Till,
        transfer: CashTransfer,
        refusal: Pair<String, String>,
    ): Nothing {
        val (code, detail) = refusal
        auditService.recordIndependently(
            PaymentAuditCommands.transfer(
                action,
                actor.actorId,
                from,
                transfer,
                refusalCode = code,
            ),
        )
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }
}
