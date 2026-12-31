package com.finaxis.platform.deposits.application.leaving

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.deposits.DepositBranchVisibility
import com.finaxis.platform.deposits.DepositOffsetDivision
import com.finaxis.platform.deposits.DepositOffsetRequest
import com.finaxis.platform.deposits.DepositOffsetResult
import com.finaxis.platform.deposits.DepositOffsets
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.PendingDepositOffset
import com.finaxis.platform.deposits.application.DepositApprovalAct
import com.finaxis.platform.deposits.application.DepositApprovalControls
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.account.DepositAccountErrors
import com.finaxis.platform.deposits.application.account.DepositHoldStore
import com.finaxis.platform.deposits.application.account.DepositMembers
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.application.requireDepositReason
import com.finaxis.platform.deposits.application.unseen
import com.finaxis.platform.deposits.domain.DepositAuditActions
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.OffsetStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * Loans paid from deposits and savings (#600, ADR 0068 N11, N13). The lending module asks and
 * approves through [DepositOffsets], in the transaction that moves the loan; a person rejects or
 * withdraws a request on their own. While the tenant has switched the second person off, the asker
 * may approve too, which the row and its audit then say. Every rule is judged when asked and again
 * when approved, but for the notice, which only has to have run out by the approval.
 *
 * Locks: the member, the request, the account.
 */
@Service
@Suppress("LongParameterList") // The collaborators of four acts; each is used directly.
class DepositOffsetService(
    private val guard: DepositPermissionGuard,
    private val members: DepositMembers,
    private val holds: DepositHoldStore,
    private val offsets: DepositOffsetStore,
    private val payment: OffsetPayment,
    private val controls: DepositApprovalControls,
    private val auditService: AuditService,
) : DepositOffsets {
    @Transactional(propagation = Propagation.MANDATORY)
    override fun request(request: DepositOffsetRequest): UUID {
        val organisationId = request.organisationId
        val stated = requireDepositReason(request.reason)
        val owner = holds.ownerOf(organisationId, request.depositAccountId) ?: unknownAccount()
        // The owner never changes, so the member may be locked before the account is read.
        val member = members.lockAdmitted(organisationId, owner) ?: unknownAccount()
        val account =
            holds.lockAccount(organisationId, request.depositAccountId) ?: unknownAccount()
        val visibility =
            guard.mutationBranchVisibility(
                request.actorId,
                organisationId,
                FamilyPolicy.of(account.family).offsetManage,
            )
        if (!visibility.covers(account.branchId)) throw unseen(visibility)
        payment.requireStated(request, account, member.businessDate)
        payment.requirePayable(
            account,
            request.pledgeReference ?: request.obligationReference,
            request.amount,
        )
        val pending =
            offsets.insert(
                NewDepositOffset(
                    account = account,
                    obligationReference = request.obligationReference,
                    amount = request.amount,
                    noticeGivenOn = request.noticeGivenOn,
                    reason = stated,
                    requestedBy = request.actorId,
                ),
            ) ?: conflict(
                LeavingErrors.OFFSET_WAITING,
                "An offset of this account for the same loan waits already.",
            )
        audit(DepositAuditActions.OFFSET_REQUEST, request.actorId, pending)
        return pending.id
    }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun pending(
        organisationId: UUID,
        depositOffsetId: UUID,
    ): PendingDepositOffset? =
        offsets
            .find(organisationId, depositOffsetId)
            ?.takeIf { it.status == OffsetStatus.PENDING }
            ?.let {
                PendingDepositOffset(
                    it.id,
                    it.depositAccountId,
                    it.memberId,
                    it.obligationReference,
                    it.amount,
                )
            }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun approve(
        organisationId: UUID,
        actorId: UUID,
        depositOffsetId: UUID,
        division: DepositOffsetDivision,
    ): DepositOffsetResult {
        val (pending, today) = lockPending(organisationId, actorId, depositOffsetId)
        if (pending.requestedBy == actorId &&
            controls.requiresSecondPerson(organisationId, DepositApprovalAct.OFFSET)
        ) {
            denySelfDecision(DepositAuditActions.OFFSET_APPROVE, actorId, pending)
        }
        val receipts = payment.pay(pending, division, today, actorId)
        val approved = offsets.approve(pending, division.parts(), actorId)
        audit(DepositAuditActions.OFFSET_APPROVE, actorId, approved)
        return DepositOffsetResult(approved.id, approved.amount, receipts)
    }

    /** Rejects [offsetId] with a reason; never the person who asked, who withdraws. */
    @Transactional
    fun reject(
        actor: DepositActor,
        policy: FamilyPolicy,
        offsetId: UUID,
        reason: String?,
    ): DepositOffset {
        val stated = requireDepositReason(reason)
        val (pending) = lockPending(actor.organisationId, actor.actorId, offsetId, policy)
        val action = DepositAuditActions.OFFSET_REJECT
        if (pending.requestedBy == actor.actorId) denySelfDecision(action, actor.actorId, pending)
        val rejected = offsets.close(pending, OffsetStatus.REJECTED, actor.actorId, stated)
        audit(action, actor.actorId, rejected)
        return rejected
    }

    /** Withdraws [offsetId] for the person who asked. */
    @Transactional
    fun withdraw(
        actor: DepositActor,
        policy: FamilyPolicy,
        offsetId: UUID,
    ): DepositOffset {
        val (pending) = lockPending(actor.organisationId, actor.actorId, offsetId, policy)
        val action = DepositAuditActions.OFFSET_WITHDRAW
        if (pending.requestedBy != actor.actorId) {
            deny(
                action,
                actor.actorId,
                pending,
                LeavingErrors.OFFSET_NOT_REQUESTER,
                "Only the person who asked may withdraw this offset.",
            )
        }
        val withdrawn = offsets.close(pending, OffsetStatus.WITHDRAWN, actor.actorId, null)
        audit(action, actor.actorId, withdrawn)
        return withdrawn
    }

    /**
     * Reads the request to learn its member, locks them, then locks and reads it again (N15), and
     * answers the business date held with it. A route names the family it is of by [policy]; one of
     * the other family is unknown to it.
     */
    private fun lockPending(
        organisationId: UUID,
        actorId: UUID,
        offsetId: UUID,
        policy: FamilyPolicy? = null,
    ): Pair<DepositOffset, LocalDate> {
        val found = offsets.find(organisationId, offsetId)
        val judged = policy ?: found?.let { FamilyPolicy.of(it.family) } ?: FamilyPolicy.all.first()
        val visibility: DepositBranchVisibility =
            guard.mutationBranchVisibility(actorId, organisationId, judged.offsetManage)
        val seen =
            found?.takeIf { it.family == judged.family && visibility.covers(it.branchId) }
                ?: throw unseen(visibility)
        val member =
            checkNotNull(members.lockAdmitted(organisationId, seen.memberId)) {
                "Only an admitted member has an account."
            }
        val locked = checkNotNull(offsets.lock(organisationId, offsetId))
        if (locked.status != OffsetStatus.PENDING) {
            conflict(LeavingErrors.OFFSET_NOT_PENDING, "The offset is not pending.")
        }
        return locked to member.businessDate
    }

    private fun unknownAccount(): Nothing =
        conflict(DepositAccountErrors.HOLD_ACCOUNT_UNKNOWN, "No such account.")

    private fun audit(
        action: String,
        actorId: UUID,
        offset: DepositOffset,
    ) = auditService.record(DepositAuditCommands.offset(action, actorId, offset))

    private fun denySelfDecision(
        action: String,
        actorId: UUID,
        offset: DepositOffset,
    ): Nothing =
        deny(
            action,
            actorId,
            offset,
            LeavingErrors.OFFSET_SELF_DECISION,
            "The person who asked may not decide this offset.",
        )

    /** Records the refusal `DENIED` in its own transaction, then raises the 403. */
    private fun deny(
        action: String,
        actorId: UUID,
        offset: DepositOffset,
        code: String,
        detail: String,
    ): Nothing {
        auditService.recordIndependently(
            DepositAuditCommands.offset(action, actorId, offset, refusalCode = code),
        )
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }
}
