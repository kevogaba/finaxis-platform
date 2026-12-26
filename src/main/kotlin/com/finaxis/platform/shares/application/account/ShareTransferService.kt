package com.finaxis.platform.shares.application.account

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MemberStandingStatus
import com.finaxis.platform.shares.ShareBranchVisibility
import com.finaxis.platform.shares.SharePermissionGuard
import com.finaxis.platform.shares.application.ShareApprovalAct
import com.finaxis.platform.shares.application.ShareApprovalControls
import com.finaxis.platform.shares.application.ShareAuditCommands
import com.finaxis.platform.shares.application.conflict
import com.finaxis.platform.shares.application.invalid
import com.finaxis.platform.shares.application.query.ShareActor
import com.finaxis.platform.shares.application.requireShareReason
import com.finaxis.platform.shares.application.unseen
import com.finaxis.platform.shares.domain.ShareAuditActions
import com.finaxis.platform.shares.domain.SharePermissions
import com.finaxis.platform.shares.domain.ShareRequestStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What a person asks when a member gives shares to another. */
data class RequestShareTransferCommand(
    val actor: ShareActor,
    val fromAccountId: UUID,
    val toMemberId: UUID,
    val amount: BigDecimal,
    val reason: String?,
) {
    override fun toString(): String = "RequestShareTransferCommand(from=$fromAccountId)"
}

/**
 * Transfers of shares between members (#556, ADR 0064 W2, D8, S16, S17, S20): one person asks, and
 * another approves with the committee's minute, which moves the shares at once. While the tenant
 * has switched the second person off, the asker may approve too, which the row and its audit then
 * say (S19). Every rule is judged when asked and again when approved, but for one: shares may be
 * asked for an applicant, and move only once they are an active member.
 *
 * Every act is authorised at the branch of the account the shares leave and joins the posting
 * transaction of its caller. Locks: both people, the request, the organisation, the share total,
 * the accounts.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
@Suppress("LongParameterList") // The collaborators of four acts; each is used directly.
class ShareTransferService(
    private val guard: SharePermissionGuard,
    private val members: ShareMembers,
    private val reader: ShareAccountReader,
    private val transfers: ShareTransferStore,
    private val movements: ShareMovementService,
    private val controls: ShareApprovalControls,
    private val auditService: AuditService,
) {
    /** Asks to transfer shares of an account. Nothing moves until the request is approved. */
    fun request(command: RequestShareTransferCommand): ShareTransfer {
        val actor = command.actor
        val reason = requireShareReason(command.reason)
        val visibility = visibility(actor, SharePermissions.TRANSFER_REQUEST)
        val organisation = actor.organisationId
        val from =
            reader.account(organisation, command.fromAccountId, visibility.restriction)
                ?: throw unseen(visibility)
        if (from.memberId == command.toMemberId) {
            invalid(
                ShareAccountErrors.TRANSFER_TO_SELF,
                "Shares are transferred to another member.",
            )
        }
        val parties = members.lockParties(organisation, from.memberId, command.toMemberId)
        requireMayGive(parties)
        requireActive(parties, orApplicant = true)
        movements.lockForTransfer(
            TransferSharesCommand(
                actor.actorId,
                from,
                command.toMemberId,
                command.amount,
                parties,
            ),
        )
        val pending =
            transfers.insert(
                NewShareTransfer(from, command.toMemberId, command.amount, actor.actorId, reason),
            )
        audit(ShareAuditActions.TRANSFER_REQUEST, actor, pending)
        return pending
    }

    /** Approves [transferId] with the committee's [minute] and moves the shares. */
    fun approve(
        actor: ShareActor,
        transferId: UUID,
        minute: CommitteeMinute,
    ): ShareTransfer {
        val visibility = visibility(actor, SharePermissions.TRANSFER_APPROVE)
        val (pending, parties) = lockPending(actor, transferId, visibility)
        requireMinute(minute, parties.businessDate)
        val organisation = actor.organisationId
        val alone = pending.requestedBy == actor.actorId
        if (alone && controls.requiresSecondPerson(organisation, ShareApprovalAct.TRANSFER)) {
            denySelfDecision(ShareAuditActions.TRANSFER_APPROVE, actor, pending)
        }
        requireMayGive(parties)
        requireActive(parties, orApplicant = false)
        val command =
            TransferSharesCommand(
                actorId = actor.actorId,
                from = checkNotNull(reader.account(organisation, pending.fromAccountId, null)),
                transfereeId = pending.toMemberId,
                amount = pending.amount,
                parties = parties,
            )
        val ready = movements.lockForTransfer(command)
        val to = movements.transfer(pending.id, command, ready)
        val approval = ShareTransferApproval(to.id, minute)
        return decided(ShareAuditActions.TRANSFER_APPROVE, actor, pending) {
            transfers.approve(pending, approval, actor.actorId)
        }
    }

    /** Rejects [transferId] with a reason; never the person who asked, who withdraws. */
    fun reject(
        actor: ShareActor,
        transferId: UUID,
        reason: String?,
    ): ShareTransfer {
        val stated = requireShareReason(reason)
        val visibility = visibility(actor, SharePermissions.TRANSFER_APPROVE)
        val (pending) = lockPending(actor, transferId, visibility)
        if (pending.requestedBy == actor.actorId) {
            denySelfDecision(ShareAuditActions.TRANSFER_REJECT, actor, pending)
        }
        return decided(ShareAuditActions.TRANSFER_REJECT, actor, pending) {
            transfers.close(pending, ShareRequestStatus.REJECTED, actor.actorId, stated)
        }
    }

    /** Withdraws [transferId] for the person who asked. */
    fun withdraw(
        actor: ShareActor,
        transferId: UUID,
    ): ShareTransfer {
        val visibility = visibility(actor, SharePermissions.TRANSFER_REQUEST)
        val (pending) = lockPending(actor, transferId, visibility)
        if (pending.requestedBy != actor.actorId) {
            deny(
                ShareAuditActions.TRANSFER_WITHDRAW,
                actor,
                pending,
                ShareAccountErrors.TRANSFER_NOT_REQUESTER,
                "Only the person who asked may withdraw this transfer.",
            )
        }
        return decided(ShareAuditActions.TRANSFER_WITHDRAW, actor, pending) {
            transfers.close(pending, ShareRequestStatus.WITHDRAWN, actor.actorId, reason = null)
        }
    }

    /** Reads the request to learn its people, locks them, then locks and reads it again (S12). */
    private fun lockPending(
        actor: ShareActor,
        transferId: UUID,
        visibility: ShareBranchVisibility,
    ): Pair<ShareTransfer, TransferParties> {
        val organisation = actor.organisationId
        val seen =
            transfers.find(organisation, transferId)?.takeIf { visibility.covers(it.branchId) }
                ?: throw unseen(visibility)
        val parties = members.lockParties(organisation, seen.fromMemberId, seen.toMemberId)
        val locked = checkNotNull(transfers.lock(organisation, transferId))
        if (locked.status != ShareRequestStatus.PENDING) {
            conflict(ShareAccountErrors.TRANSFER_NOT_PENDING, "The transfer is not pending.")
        }
        return locked to parties
    }

    /** A member who is leaving may still give their shares away: that is how some leave (S1). */
    private fun requireMayGive(parties: TransferParties) {
        if (parties.transferor == MemberStandingStatus.EXITED) {
            conflict(
                ShareAccountErrors.MEMBER_NOT_ELIGIBLE,
                "The member has left the society.",
            )
        }
    }

    private fun requireActive(
        parties: TransferParties,
        orApplicant: Boolean,
    ) {
        val admissible =
            parties.transferee == MemberStandingStatus.ACTIVE ||
                (orApplicant && parties.transferee == MemberStandingStatus.NOT_ADMITTED)
        if (!admissible) {
            conflict(
                ShareAccountErrors.TRANSFEREE_NOT_ACTIVE,
                "The person to receive the shares is not an active member.",
            )
        }
    }

    private fun requireMinute(
        minute: CommitteeMinute,
        today: LocalDate,
    ) {
        val length = minute.reference.codePointCount(0, minute.reference.length)
        if (minute.reference.isBlank() ||
            length > MAX_MINUTE_REFERENCE ||
            minute.metOn.isAfter(today)
        ) {
            invalid(
                ShareAccountErrors.COMMITTEE_MINUTE_INVALID,
                "The committee's minute has a reference of 1 to 200 characters and a date that " +
                    "is not after the business date.",
            )
        }
    }

    private fun visibility(
        actor: ShareActor,
        permission: String,
    ): ShareBranchVisibility =
        guard.mutationBranchVisibility(actor.actorId, actor.organisationId, permission)

    private fun decided(
        action: String,
        actor: ShareActor,
        pending: ShareTransfer,
        write: () -> Boolean,
    ): ShareTransfer {
        check(write()) { "The locked pending transfer was not decided." }
        val after = checkNotNull(transfers.find(pending.organisationId, pending.id))
        audit(action, actor, after)
        return after
    }

    private fun audit(
        action: String,
        actor: ShareActor,
        transfer: ShareTransfer,
    ) = auditService.record(ShareAuditCommands.transfer(action, actor.actorId, transfer))

    private fun denySelfDecision(
        action: String,
        actor: ShareActor,
        transfer: ShareTransfer,
    ): Nothing =
        deny(
            action,
            actor,
            transfer,
            ShareAccountErrors.TRANSFER_SELF_DECISION,
            "The person who asked may not decide this transfer.",
        )

    /** Records the refusal `DENIED` in its own transaction, then raises the 403. */
    private fun deny(
        action: String,
        actor: ShareActor,
        transfer: ShareTransfer,
        code: String,
        detail: String,
    ): Nothing {
        auditService.recordIndependently(
            ShareAuditCommands.transfer(action, actor.actorId, transfer, refusalCode = code),
        )
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }

    private companion object {
        const val MAX_MINUTE_REFERENCE = 200
    }
}
