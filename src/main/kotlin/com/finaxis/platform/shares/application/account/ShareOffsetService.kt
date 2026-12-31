package com.finaxis.platform.shares.application.account

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.shares.PendingShareOffset
import com.finaxis.platform.shares.ShareBranchVisibility
import com.finaxis.platform.shares.ShareOffsetDivision
import com.finaxis.platform.shares.ShareOffsetRequest
import com.finaxis.platform.shares.ShareOffsetResult
import com.finaxis.platform.shares.ShareOffsets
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
 * Offsets of shares against a loan (#558, ADR 0064 W5, S5, S19). The lending module asks and
 * approves through [ShareOffsets], in the transaction that moves the loan; a person rejects or
 * withdraws a request on their own. While the tenant has switched the second person off, the asker
 * may approve too, which the row and its audit then say. Every rule is judged when asked and again
 * when approved, but for the notice, which only has to have run out by the approval.
 *
 * Every act is authorised at the account's branch and joins the posting transaction of its caller.
 * Locks: the member, the request, the organisation, the share total, the account.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
@Suppress("LongParameterList") // The collaborators of four acts; each is used directly.
class ShareOffsetService(
    private val guard: SharePermissionGuard,
    private val members: ShareMembers,
    private val reader: ShareAccountReader,
    private val offsets: ShareOffsetStore,
    private val movements: ShareMovementService,
    private val rules: ShareOffsetRules,
    private val controls: ShareApprovalControls,
    private val auditService: AuditService,
) : ShareOffsets {
    override fun request(request: ShareOffsetRequest): UUID {
        val organisation = request.organisationId
        val actorId = request.actorId
        val grounds =
            ShareOffsetGrounds(
                kind = request.kind,
                loanReference = request.loanReference,
                noticeGivenOn = request.noticeGivenOn,
                approvingOfficers = request.approvingOfficers,
                reason = requireShareReason(request.reason),
            )
        val visibility = visibility(organisation, actorId, SharePermissions.OFFSET_REQUEST)
        val account =
            reader.account(organisation, request.shareAccountId, visibility.restriction)
                ?: throw unseen(visibility)
        val member = members.lock(organisation, account.memberId, visibility)
        rules.requireStated(grounds, member.businessDate)
        val command = OffsetSharesCommand(actorId, account, request.amount, member)
        requireAllowed(movements.lockForOffset(command), grounds, member)
        val pending =
            offsets.insert(NewShareOffset(account, grounds, request.amount, actorId))
        audit(ShareAuditActions.OFFSET_REQUEST, actorId, pending)
        return pending.id
    }

    override fun pending(
        organisationId: UUID,
        shareOffsetId: UUID,
    ): PendingShareOffset? =
        offsets
            .find(organisationId, shareOffsetId)
            ?.takeIf { it.status == ShareRequestStatus.PENDING }
            ?.let { PendingShareOffset(it.id, it.memberId, it.grounds.loanReference, it.amount) }

    override fun approve(
        organisationId: UUID,
        actorId: UUID,
        shareOffsetId: UUID,
        division: ShareOffsetDivision,
    ): ShareOffsetResult {
        val visibility = visibility(organisationId, actorId, SharePermissions.OFFSET_APPROVE)
        val (pending, member) = lockPending(organisationId, shareOffsetId, visibility)
        if (pending.requestedBy == actorId &&
            controls.requiresSecondPerson(organisationId, ShareApprovalAct.OFFSET)
        ) {
            denySelfDecision(ShareAuditActions.OFFSET_APPROVE, actorId, pending)
        }
        rules.requireNoticeServed(pending, member.businessDate)
        val account =
            checkNotNull(reader.account(organisationId, pending.shareAccountId, null))
        val command = OffsetSharesCommand(actorId, account, pending.amount, member)
        val ready = movements.lockForOffset(command)
        requireAllowed(ready, pending.grounds, member)
        val receipts = movements.offset(pending, division, ready, actorId)
        decided(ShareAuditActions.OFFSET_APPROVE, actorId, pending, ShareRequestStatus.APPROVED)
        return ShareOffsetResult(pending.id, pending.amount, receipts)
    }

    /** Rejects [offsetId] with a reason; never the person who asked, who withdraws. */
    fun reject(
        actor: ShareActor,
        offsetId: UUID,
        reason: String?,
    ): ShareOffset {
        val stated = requireShareReason(reason)
        val visibility =
            visibility(actor.organisationId, actor.actorId, SharePermissions.OFFSET_APPROVE)
        val (pending) = lockPending(actor.organisationId, offsetId, visibility)
        val action = ShareAuditActions.OFFSET_REJECT
        if (pending.requestedBy == actor.actorId) denySelfDecision(action, actor.actorId, pending)
        return decided(action, actor.actorId, pending, ShareRequestStatus.REJECTED, stated)
    }

    /** Withdraws [offsetId] for the person who asked. */
    fun withdraw(
        actor: ShareActor,
        offsetId: UUID,
    ): ShareOffset {
        val visibility =
            visibility(actor.organisationId, actor.actorId, SharePermissions.OFFSET_REQUEST)
        val (pending) = lockPending(actor.organisationId, offsetId, visibility)
        val action = ShareAuditActions.OFFSET_WITHDRAW
        if (pending.requestedBy != actor.actorId) {
            deny(
                action,
                actor.actorId,
                pending,
                ShareAccountErrors.OFFSET_NOT_REQUESTER,
                "Only the person who asked may withdraw this offset.",
            )
        }
        return decided(action, actor.actorId, pending, ShareRequestStatus.WITHDRAWN)
    }

    /** Reads the request to learn its member, locks them, then locks and reads it again (S12). */
    private fun lockPending(
        organisation: UUID,
        offsetId: UUID,
        visibility: ShareBranchVisibility,
    ): Pair<ShareOffset, LockedMember> {
        val seen =
            offsets.find(organisation, offsetId)?.takeIf { visibility.covers(it.branchId) }
                ?: throw unseen(visibility)
        val member = members.lock(organisation, seen.memberId, visibility)
        val locked = checkNotNull(offsets.lock(organisation, offsetId))
        if (locked.status != ShareRequestStatus.PENDING) {
            conflict(ShareAccountErrors.OFFSET_NOT_PENDING, "The offset is not pending.")
        }
        return locked to member
    }

    private fun requireAllowed(
        ready: ReadyOffset,
        grounds: ShareOffsetGrounds,
        member: LockedMember,
    ) = rules.requireAllowed(
        ready.account,
        grounds.kind,
        member.status,
        ready.terms,
        member.businessDate,
    )

    private fun visibility(
        organisation: UUID,
        actorId: UUID,
        permission: String,
    ): ShareBranchVisibility = guard.mutationBranchVisibility(actorId, organisation, permission)

    private fun decided(
        action: String,
        actorId: UUID,
        pending: ShareOffset,
        to: ShareRequestStatus,
        reason: String? = null,
    ): ShareOffset {
        check(offsets.decide(pending, to, actorId, reason)) {
            "The locked pending offset was not decided."
        }
        val after = checkNotNull(offsets.find(pending.organisationId, pending.id))
        audit(action, actorId, after)
        return after
    }

    private fun audit(
        action: String,
        actorId: UUID,
        offset: ShareOffset,
    ) = auditService.record(ShareAuditCommands.offset(action, actorId, offset))

    private fun denySelfDecision(
        action: String,
        actorId: UUID,
        offset: ShareOffset,
    ): Nothing =
        deny(
            action,
            actorId,
            offset,
            ShareAccountErrors.OFFSET_SELF_DECISION,
            "The person who asked may not decide this offset.",
        )

    /** Records the refusal `DENIED` in its own transaction, then raises the 403. */
    private fun deny(
        action: String,
        actorId: UUID,
        offset: ShareOffset,
        code: String,
        detail: String,
    ): Nothing {
        auditService.recordIndependently(
            ShareAuditCommands.offset(action, actorId, offset, refusalCode = code),
        )
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }
}
