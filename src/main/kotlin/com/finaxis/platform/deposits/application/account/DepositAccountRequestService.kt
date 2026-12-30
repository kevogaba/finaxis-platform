package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.application.DepositApprovalAct
import com.finaxis.platform.deposits.application.DepositApprovalControls
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.application.requireDepositReason
import com.finaxis.platform.deposits.application.unseen
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.DepositAuditActions
import com.finaxis.platform.deposits.domain.DepositRequestKind
import com.finaxis.platform.deposits.domain.DepositRequestStatus
import com.finaxis.platform.deposits.domain.FamilyPolicy
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Acts on an account that a second person approves (#588, ADR 0068 N13): one person asks, another
 * approves or rejects, and nothing happens to the account until then. While the tenant has
 * switched the second person off, the asker may approve if they hold the approval code, which the
 * row and its audit then say.
 *
 * Asking and withdrawing need the family's `maintain` code at the account's branch, deciding its
 * `approve` code. Locks: the request, the organisation (only when the asker approves), the
 * account.
 */
@Service
class DepositAccountRequestService(
    private val guard: DepositPermissionGuard,
    private val accounts: DepositAccountStore,
    private val requests: DepositAccountRequestStore,
    private val controls: DepositApprovalControls,
    private val auditService: AuditService,
) {
    /** Asks for [kind] on the account [accountId], with a reason. */
    @Transactional
    fun request(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
        kind: DepositRequestKind,
        reason: String?,
    ): DepositAccountRequest {
        val stated = requireDepositReason(reason)
        val visibility =
            guard.mutationBranchVisibility(
                actor.actorId,
                actor.organisationId,
                policy.accountMaintain,
            )
        val account =
            accounts
                .lock(FamilyScope(actor.organisationId, policy.family), accountId)
                ?.takeIf { visibility.covers(it.branchId) }
                ?: throw unseen(visibility)
        requireMove(account, kind)
        val request =
            requests.insert(account, kind, actor.actorId, stated)
                ?: conflict(
                    DepositAccountErrors.REQUEST_PENDING_EXISTS,
                    "A request about this account already awaits a decision.",
                )
        audit(DepositAuditActions.REQUEST_CREATE, actor, request)
        return request
    }

    /** Approves a request and does what it asks, if the account still allows it. */
    @Transactional
    fun approve(
        actor: DepositActor,
        policy: FamilyPolicy,
        requestId: UUID,
    ): DepositAccountRequest {
        val pending = lockPending(actor, policy, policy.accountApprove, requestId)
        if (pending.requestedBy == actor.actorId &&
            controls.requiresSecondPerson(
                actor.organisationId,
                DepositApprovalAct.ACCOUNT_REQUEST,
            )
        ) {
            denySelfDecision(DepositAuditActions.REQUEST_APPROVE, actor, pending)
        }
        val scope = FamilyScope(actor.organisationId, policy.family)
        val account = checkNotNull(accounts.lock(scope, pending.depositAccountId))
        accounts.changeStatus(account, requireMove(account, pending.kind), actor.actorId)
        return decide(
            DepositAuditActions.REQUEST_APPROVE,
            actor,
            policy,
            pending,
            DepositRequestStatus.APPROVED,
        )
    }

    /** Rejects a request with a reason; never the person who asked, who withdraws. */
    @Transactional
    fun reject(
        actor: DepositActor,
        policy: FamilyPolicy,
        requestId: UUID,
        reason: String?,
    ): DepositAccountRequest {
        val stated = requireDepositReason(reason)
        val pending = lockPending(actor, policy, policy.accountApprove, requestId)
        if (pending.requestedBy == actor.actorId) {
            denySelfDecision(DepositAuditActions.REQUEST_REJECT, actor, pending)
        }
        return decide(
            DepositAuditActions.REQUEST_REJECT,
            actor,
            policy,
            pending,
            DepositRequestStatus.REJECTED,
            stated,
        )
    }

    /** Withdraws a request for the person who asked. */
    @Transactional
    fun withdraw(
        actor: DepositActor,
        policy: FamilyPolicy,
        requestId: UUID,
    ): DepositAccountRequest {
        val pending = lockPending(actor, policy, policy.accountMaintain, requestId)
        if (pending.requestedBy != actor.actorId) {
            deny(
                DepositAuditActions.REQUEST_WITHDRAW,
                actor,
                pending,
                DepositAccountErrors.REQUEST_NOT_REQUESTER,
                "Only the person who asked may withdraw this request.",
            )
        }
        return decide(
            DepositAuditActions.REQUEST_WITHDRAW,
            actor,
            policy,
            pending,
            DepositRequestStatus.WITHDRAWN,
        )
    }

    private fun requireMove(
        account: DepositAccount,
        kind: DepositRequestKind,
    ): DepositAccountStatus =
        kind.moves(account.status) ?: conflict(
            DepositAccountErrors.REQUEST_NOT_POSSIBLE,
            "This cannot be done to the account as it is now.",
        )

    private fun lockPending(
        actor: DepositActor,
        policy: FamilyPolicy,
        permission: String,
        requestId: UUID,
    ): DepositAccountRequest {
        val visibility =
            guard.mutationBranchVisibility(actor.actorId, actor.organisationId, permission)
        val request =
            requests
                .find(
                    FamilyScope(actor.organisationId, policy.family),
                    requestId,
                    forUpdate = true,
                )?.takeIf { visibility.covers(it.branchId) }
                ?: throw unseen(visibility)
        if (request.status != DepositRequestStatus.PENDING) {
            conflict(DepositAccountErrors.REQUEST_NOT_PENDING, "The request is not pending.")
        }
        return request
    }

    @Suppress("LongParameterList") // Named by its three callers above.
    private fun decide(
        action: String,
        actor: DepositActor,
        policy: FamilyPolicy,
        pending: DepositAccountRequest,
        to: DepositRequestStatus,
        reason: String? = null,
    ): DepositAccountRequest {
        check(requests.decide(pending, to, actor.actorId, reason)) {
            "The locked pending request was not decided."
        }
        val scope = FamilyScope(pending.organisationId, policy.family)
        val after = checkNotNull(requests.find(scope, pending.id))
        audit(action, actor, after)
        return after
    }

    private fun audit(
        action: String,
        actor: DepositActor,
        request: DepositAccountRequest,
    ) = auditService.record(DepositAuditCommands.request(action, actor.actorId, request))

    private fun denySelfDecision(
        action: String,
        actor: DepositActor,
        request: DepositAccountRequest,
    ): Nothing =
        deny(
            action,
            actor,
            request,
            DepositAccountErrors.REQUEST_SELF_DECISION,
            "The person who asked may not decide this request.",
        )

    /** Records the refusal `DENIED` in its own transaction, then raises the 403. */
    private fun deny(
        action: String,
        actor: DepositActor,
        request: DepositAccountRequest,
        code: String,
        detail: String,
    ): Nothing {
        auditService.recordIndependently(
            DepositAuditCommands.request(action, actor.actorId, request, refusalCode = code),
        )
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }
}
