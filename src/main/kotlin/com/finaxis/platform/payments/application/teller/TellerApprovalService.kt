package com.finaxis.platform.payments.application.teller

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.TellerAuditCommands
import com.finaxis.platform.payments.application.TellerLimitSwitch
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.invalid
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.receipt.ReceiptChecks
import com.finaxis.platform.payments.application.requirePaymentReason
import com.finaxis.platform.payments.application.till.HeldTill
import com.finaxis.platform.payments.application.unseen
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.TellerApprovalStatus
import com.finaxis.platform.payments.domain.TellerOperation
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/** Cash above a teller's own limit: a member and an amount to take, or a payout to pay. */
data class TellerRequest(
    val operation: TellerOperation,
    /** For a `RECEIPT` only. */
    val memberId: UUID?,
    /** For a `RECEIPT` only. */
    val amount: BigDecimal?,
    /** For a `PAYOUT` only. */
    val payoutId: UUID?,
) {
    override fun toString(): String = "TellerRequest(operation=$operation)"
}

/** Reads what a request is about, and refuses what could not be done anyway. */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class TellerRequests(
    private val checks: ReceiptChecks,
    private val payable: TellerPayouts,
) {
    /** The act [request] asks for, its member held. */
    fun actOf(
        actor: PaymentActor,
        currencyCode: String,
        request: TellerRequest,
    ): TellerAct {
        val act =
            when (request.operation) {
                TellerOperation.PAYOUT -> payoutOf(actor, request)
                TellerOperation.RECEIPT -> receiptOf(currencyCode, request)
            } ?: invalid(
                PaymentErrors.TELLER_APPROVAL_INVALID,
                "A receipt names a member and an amount; a payout names the payout.",
            )
        val standing = checks.holdMember(actor, act.memberId)
        if (act.operation == TellerOperation.RECEIPT) checks.requireStaying(standing)
        return act
    }

    /** The payout [request] names and nothing else, or null when it is not stated so. */
    private fun payoutOf(
        actor: PaymentActor,
        request: TellerRequest,
    ): TellerAct? =
        request.payoutId
            ?.takeIf { request.memberId == null && request.amount == null }
            ?.let { payable.find(actor, it).also(payable::requirePayable).asAct() }

    /** The money [request] says a member brings, or null when it is not stated so. */
    private fun receiptOf(
        currencyCode: String,
        request: TellerRequest,
    ): TellerAct? {
        val memberId = request.memberId?.takeIf { request.payoutId == null } ?: return null
        val amount = request.amount ?: return null
        val fitted = checks.amount(amount, currencyCode)
        return TellerAct(TellerOperation.RECEIPT, memberId, null, fitted, currencyCode)
    }
}

/**
 * Asks for cash above one's own limit, and decides it (#578, ADR 0067 M11). Another person whose
 * own limit covers the amount approves, unless the tenant switched the second person off (ADR
 * 0066); a teller who then approves their own is above their limit by definition, so only the
 * permission is asked of them. An approval is good for one act at the same session, and ends with
 * it.
 *
 * Locks: the member, the session, the till, the approval.
 */
@Service
@Transactional
@Suppress("LongParameterList") // The collaborators of four acts; each is used directly.
class TellerApprovalService(
    private val guard: PaymentPermissionGuard,
    private val checks: ReceiptChecks,
    private val sessions: TellerSessions,
    private val requests: TellerRequests,
    private val authority: TellerAuthority,
    private val approvals: TellerApprovalStore,
    private val switches: MakerCheckerSwitches,
    private val secondPerson: TellerLimitSwitch,
    private val auditService: AuditService,
) {
    /** Asks at the caller's own open session. */
    fun request(
        actor: PaymentActor,
        sessionId: UUID,
        request: TellerRequest,
    ): TellerApproval {
        val seen =
            sessions.find(
                actor,
                sessionId,
                visibility(actor, PaymentPermissions.SESSION_OPERATE),
            )
        val act = requests.actOf(actor, seen.till.currencyCode, request)
        val held = sessions.lockOwn(actor, seen)
        sessions.requireServing(held, checks.openDay(actor.organisationId))
        if (!authority.isOver(actor.actorId, held, act)) {
            conflict(
                PaymentErrors.TELLER_APPROVAL_NOT_NEEDED,
                "This is within your own limit; do it without an approval.",
            )
        }
        val pending =
            try {
                approvals.insert(held.session, act, actor.actorId)
            } catch (duplicate: DuplicateKeyException) {
                throw ConflictException(
                    code = PaymentErrors.TELLER_APPROVAL_WAITING,
                    safeDetail = "Paying this payout was asked for already.",
                    cause = duplicate,
                )
            }
        audit(PaymentAuditActions.TELLER_REQUEST, actor, held, pending)
        return pending
    }

    /** Allows what was asked, once. */
    fun approve(
        actor: PaymentActor,
        approvalId: UUID,
    ): TellerApproval {
        val act = PaymentAuditActions.TELLER_APPROVE
        val (held, pending) = lockPending(actor, approvalId, PaymentPermissions.TELLER_APPROVE)
        if (pending.requestedBy == actor.actorId) {
            if (switches.requiresSecondPerson(actor.organisationId, secondPerson)) {
                denySelfDecision(act, actor, held, pending)
            }
        } else if (authority.isOver(actor.actorId, held, pending.act)) {
            deny(
                act,
                actor,
                held,
                pending,
                PaymentErrors.AUTHORITY_LIMIT to
                    "The amount is above your authority limit for this act.",
            )
        }
        val approved =
            approvals.decide(pending, TellerApprovalStatus.APPROVED, null, actor.actorId)
        audit(act, actor, held, approved)
        return approved
    }

    /** Refuses it with a reason; never the person who asked, who withdraws. */
    fun reject(
        actor: PaymentActor,
        approvalId: UUID,
        reason: String?,
    ): TellerApproval {
        val act = PaymentAuditActions.TELLER_REJECT
        val (held, pending) = lockPending(actor, approvalId, PaymentPermissions.TELLER_APPROVE)
        val stated = requirePaymentReason(reason)
        if (pending.requestedBy == actor.actorId) denySelfDecision(act, actor, held, pending)
        val rejected =
            approvals.decide(pending, TellerApprovalStatus.REJECTED, stated, actor.actorId)
        audit(act, actor, held, rejected)
        return rejected
    }

    /** Takes a request back for the person who asked. */
    fun withdraw(
        actor: PaymentActor,
        approvalId: UUID,
    ): TellerApproval {
        val act = PaymentAuditActions.TELLER_WITHDRAW
        val (held, pending) = lockPending(actor, approvalId, PaymentPermissions.SESSION_OPERATE)
        if (pending.requestedBy != actor.actorId) {
            deny(
                act,
                actor,
                held,
                pending,
                PaymentErrors.TELLER_APPROVAL_NOT_REQUESTER to
                    "Only the person who asked may withdraw this request.",
            )
        }
        val withdrawn =
            approvals.decide(pending, TellerApprovalStatus.WITHDRAWN, null, actor.actorId)
        audit(act, actor, held, withdrawn)
        return withdrawn
    }

    private fun visibility(
        actor: PaymentActor,
        permission: String,
    ) = guard.mutationBranchVisibility(actor.actorId, actor.organisationId, permission)

    private fun lockPending(
        actor: PaymentActor,
        approvalId: UUID,
        permission: String,
    ): Pair<HeldTill, TellerApproval> {
        val visibility = visibility(actor, permission)
        val seen =
            approvals.find(actor.organisationId, approvalId) ?: throw unseen(visibility)
        val held = sessions.lock(sessions.find(actor, seen.tillSessionId, visibility))
        val pending =
            checkNotNull(approvals.find(actor.organisationId, approvalId, forUpdate = true))
        if (pending.status != TellerApprovalStatus.PENDING) {
            conflict(PaymentErrors.TELLER_APPROVAL_NOT_PENDING, "The request is not pending.")
        }
        return held to pending
    }

    private fun audit(
        action: String,
        actor: PaymentActor,
        held: HeldTill,
        approval: TellerApproval,
    ) = auditService.record(
        TellerAuditCommands.approval(action, actor.actorId, held.till, approval),
    )

    private fun denySelfDecision(
        action: String,
        actor: PaymentActor,
        held: HeldTill,
        approval: TellerApproval,
    ): Nothing =
        deny(
            action,
            actor,
            held,
            approval,
            PaymentErrors.TELLER_APPROVAL_SELF_DECISION to
                "The person who asked may not decide on this request.",
        )

    /** Records the refusal `DENIED` in its own transaction, then raises the 403. */
    private fun deny(
        action: String,
        actor: PaymentActor,
        held: HeldTill,
        approval: TellerApproval,
        refusal: Pair<String, String>,
    ): Nothing {
        val (code, detail) = refusal
        auditService.recordIndependently(
            TellerAuditCommands.approval(
                action,
                actor.actorId,
                held.till,
                approval,
                refusalCode = code,
            ),
        )
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }
}
