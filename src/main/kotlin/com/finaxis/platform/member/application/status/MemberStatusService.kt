package com.finaxis.platform.member.application.status

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.ExpectedState
import com.finaxis.platform.member.application.MemberApplicationLock
import com.finaxis.platform.member.application.MemberAuditCommands
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberMove
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.MemberStateChange
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.application.requireNotErased
import com.finaxis.platform.member.application.requireStatedReason
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberEvents
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.MemberStatusChangeKind
import com.finaxis.platform.member.domain.MemberStatusRequestStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

/** A status change to propose, naming the member's version the caller read. */
data class RequestMemberStatusCommand(
    val actor: MemberActor,
    val memberId: UUID,
    val rowVersion: Long,
    val kind: MemberStatusChangeKind,
    val reason: String,
) {
    init {
        requireStatedReason(reason)
    }

    override fun toString(): String = "RequestMemberStatusCommand(memberId=$memberId, kind=$kind)"
}

/** An act on one request, naming the **request's** version the caller read. */
data class MemberStatusActCommand(
    val actor: MemberActor,
    val memberId: UUID,
    val requestId: UUID,
    val rowVersion: Long,
)

/** A rejection and why. The string form holds no reason. */
data class RejectMemberStatusCommand(
    val act: MemberStatusActCommand,
    val reason: String,
) {
    init {
        requireStatedReason(reason)
    }

    override fun toString(): String = "RejectMemberStatusCommand(request=${act.requestId})"
}

private data class InHand(
    val member: MemberRecord,
    val request: MemberStatusRequest,
)

/**
 * Suspends, lifts a suspension and reactivates, always by request and a second person's decision
 * (ADR 0062 D9): `member_status.change` proposes and withdraws, `member_status.approve` decides,
 * each at the home branch. A request changes nothing on the member until it is approved. Every act
 * holds the member row, then the request row.
 */
@Service
class MemberStatusService(
    private val guard: MemberPermissionGuard,
    private val members: MemberApplicationLock,
    private val requests: MemberStatusRequestStore,
    private val stateChange: MemberStateChange,
    private val auditService: AuditService,
    private val secondPerson: MemberStatusSecondPerson,
) {
    /** Proposes a change; the member stays as they are. */
    @Transactional
    fun request(command: RequestMemberStatusCommand): MemberStatusRequest {
        val actor = command.actor
        val member = lockMember(actor, command.memberId, MemberPermissions.STATUS_CHANGE)
        members.requireState(member, expected(command.kind, command.rowVersion))
        val request =
            requests.insert(
                NewMemberStatusRequest(
                    actor.organisationId,
                    member.id,
                    command.kind,
                    command.reason,
                    actor.actorId,
                ),
            ) ?: throw ConflictException(
                code = MemberErrors.STATUS_REQUEST_PENDING,
                safeDetail = "The member's pending status change is decided first.",
            )
        record(
            MemberAuditActions.STATUS_REQUEST,
            actor.actorId,
            member,
            request,
            mapOf(MemberAuditCommands.REASON_LENGTH to command.reason.length),
        )
        return request
    }

    /** Takes back a pending request, by whoever asked. */
    @Transactional
    fun withdraw(command: MemberStatusActCommand): MemberStatusRequest {
        val hand = hold(command, MemberPermissions.STATUS_CHANGE)
        val actorId = command.actor.actorId
        if (hand.request.requestedBy != actorId) {
            deny(
                MemberAuditActions.STATUS_WITHDRAW,
                actorId,
                hand,
                MemberErrors.STATUS_REQUEST_NOT_REQUESTER,
                "Only the person who asked may withdraw it.",
            )
        }
        val withdrawn = decide(hand.request, MemberStatusRequestStatus.WITHDRAWN, actorId, null)
        record(MemberAuditActions.STATUS_WITHDRAW, actorId, hand.member, withdrawn)
        return withdrawn
    }

    /**
     * Refuses a pending request, with a reason, by a second person unless the tenant's switch is
     * off.
     */
    @Transactional
    fun reject(command: RejectMemberStatusCommand): MemberStatusRequest {
        val hand = hold(command.act, MemberPermissions.STATUS_APPROVE)
        val actorId = command.act.actor.actorId
        val self = selfDecision(actorId, hand, MemberAuditActions.STATUS_REJECT)
        val rejected =
            decide(hand.request, MemberStatusRequestStatus.REJECTED, actorId, command.reason)
        record(
            MemberAuditActions.STATUS_REJECT,
            actorId,
            hand.member,
            rejected,
            mapOf<String, Any>(MemberAuditCommands.REASON_LENGTH to command.reason.length) + self,
        )
        return rejected
    }

    /**
     * Applies a pending request, by a second person unless the tenant's switch is off. The member
     * must still be in the state the change starts from. A suspension sends `member.suspended`.
     */
    @Transactional
    fun approve(command: MemberStatusActCommand): MemberStatusRequest {
        val hand = hold(command, MemberPermissions.STATUS_APPROVE)
        val actorId = command.actor.actorId
        val self = selfDecision(actorId, hand, MemberAuditActions.STATUS_APPROVE)
        val kind = hand.request.kind
        hand.member.requireNotErased()
        if (hand.member.status != kind.from) throw notAllowed()
        val changed =
            stateChange.apply(
                actorId,
                hand.member,
                MemberMove(
                    transition = kind.transition,
                    desired = hand.member,
                    event =
                        MemberEvents.SUSPENDED.takeIf { kind == MemberStatusChangeKind.SUSPEND },
                    reason = hand.request.reason,
                ),
            )
        val approved = decide(hand.request, MemberStatusRequestStatus.APPROVED, actorId, null)
        record(MemberAuditActions.STATUS_APPROVE, actorId, changed, approved, self)
        return approved
    }

    private fun lockMember(
        actor: MemberActor,
        memberId: UUID,
        permission: String,
    ): MemberRecord =
        members.lock(
            actor,
            guard.mutationBranchVisibility(actor.actorId, actor.organisationId, permission),
            memberId,
        )

    private fun hold(
        command: MemberStatusActCommand,
        permission: String,
    ): InHand {
        val member = lockMember(command.actor, command.memberId, permission)
        val request =
            requests.lock(command.actor.organisationId, member.id, command.requestId)
                ?: throw ResourceNotFoundException()
        requireUnchanged(request, command.rowVersion)
        return InHand(member, request)
    }

    private fun requireUnchanged(
        request: MemberStatusRequest,
        rowVersion: Long,
    ) {
        val refusal =
            when {
                request.status != MemberStatusRequestStatus.PENDING -> {
                    MemberErrors.STATUS_REQUEST_NOT_PENDING to
                        "The status change is no longer pending."
                }

                request.rowVersion != rowVersion -> {
                    MemberErrors.STATUS_REQUEST_STALE to
                        "The status change was written since it was read."
                }

                else -> {
                    null
                }
            }
        refusal?.let { (code, detail) -> throw ConflictException(code = code, safeDetail = detail) }
    }

    private fun expected(
        kind: MemberStatusChangeKind,
        rowVersion: Long,
    ) = ExpectedState(
        rowVersion,
        setOf(kind.from),
        MemberErrors.STATUS_CHANGE_NOT_ALLOWED,
        NOT_ALLOWED_DETAIL,
    )

    private fun notAllowed() =
        ConflictException(
            code = MemberErrors.STATUS_CHANGE_NOT_ALLOWED,
            safeDetail = NOT_ALLOWED_DETAIL,
        )

    /**
     * The facts of a decision: empty for a second person. Whoever asked is refused unless the
     * tenant's switch is off, and is then marked as a self-approval.
     */
    private fun selfDecision(
        actorId: UUID,
        hand: InHand,
        action: String,
    ): Map<String, Any> {
        if (hand.request.requestedBy != actorId) return emptyMap()
        if (secondPerson.requiredBy(hand.member.organisationId)) {
            deny(
                action,
                actorId,
                hand,
                MemberErrors.STATUS_CHECKER_IS_REQUESTER,
                "A status change is decided by a second person.",
            )
        }
        return mapOf(MemberAuditCommands.SELF_APPROVED to true)
    }

    private fun deny(
        action: String,
        actorId: UUID,
        hand: InHand,
        code: String,
        detail: String,
    ): Nothing {
        members.deny(action, actorId, hand.member, code, statusRequestAuditFacts(hand.request))
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }

    private fun decide(
        request: MemberStatusRequest,
        status: MemberStatusRequestStatus,
        actorId: UUID,
        reason: String?,
    ): MemberStatusRequest =
        requests.decide(
            request,
            request.copy(
                status = status,
                decidedBy = actorId,
                decidedAt = Instant.now(),
                decisionReason = reason,
            ),
            actorId,
        )

    private fun record(
        action: String,
        actorId: UUID,
        member: MemberRecord,
        request: MemberStatusRequest,
        facts: Map<String, Any> = emptyMap(),
    ) {
        auditService.record(
            MemberAuditCommands.success(
                action,
                actorId,
                member,
                statusRequestAuditFacts(request) + facts,
            ),
        )
    }

    private companion object {
        const val NOT_ALLOWED_DETAIL =
            "Only an active member is suspended, a suspended one lifted and a dormant one " +
                "reactivated."
    }
}

/** Which request an act was on: its id, kind and state, never a reason. */
private fun statusRequestAuditFacts(request: MemberStatusRequest): Map<String, Any> =
    mapOf(
        MemberAuditCommands.REQUEST_ID to request.id.toString(),
        MemberAuditCommands.REQUEST_KIND to request.kind.name,
        MemberAuditCommands.OUTCOME_CODE to request.status.name,
    )
