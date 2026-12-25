package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.MemberStatus
import com.finaxis.platform.member.domain.MemberTransition
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/**
 * Gives up a `DRAFT` or `APPROVED` application (ADR 0062, decision 23), with a reason: its author
 * under `member.capture`, anyone else, or an author who no longer
 * captures, under `member.approve`, at the home branch. There is no
 * withdrawal from `SUBMITTED` or `UNDER_REVIEW`: a checker returns or rejects first.
 */
@Service
class MemberWithdrawalService(
    private val guard: MemberPermissionGuard,
    private val applications: MemberApplicationLock,
    private val release: MemberApplicationRelease,
    private val stateChange: MemberStateChange,
    private val auditService: AuditService,
) {
    /** The withdrawn application. No message is sent. */
    @Transactional
    fun withdraw(command: MemberReasonCommand): MemberRecord {
        val actor = command.actor
        val visibility =
            guard.branchVisibility(actor.actorId, actor.organisationId, MemberPermissions.VIEW)
        if (visibility.isNone) throw MissingPermissionException(MemberPermissions.VIEW)
        val member = applications.lock(actor, visibility, command.memberId)
        guard.requireBranchPermission(
            actor.actorId,
            actor.organisationId,
            member.homeBranchId,
            if (authorMayCapture(actor, member)) {
                MemberPermissions.CAPTURE
            } else {
                MemberPermissions.APPROVE
            },
        )
        applications.requireState(
            member,
            ExpectedState(
                command.rowVersion,
                setOf(MemberStatus.DRAFT, MemberStatus.APPROVED),
                MemberErrors.NOT_WITHDRAWABLE,
                "Only a draft or approved application is withdrawn.",
            ),
        )
        release.closed(actor.actorId, member)
        val withdrawn =
            stateChange.apply(
                actor.actorId,
                member,
                MemberMove(
                    transition =
                        if (member.status == MemberStatus.DRAFT) {
                            MemberTransition.WITHDRAW
                        } else {
                            MemberTransition.WITHDRAW_APPROVED
                        },
                    desired = member,
                    reason = command.reason,
                ),
            )
        auditService.record(
            MemberAuditCommands.success(
                MemberAuditActions.WITHDRAW,
                actor.actorId,
                withdrawn,
                mapOf(MemberAuditCommands.REASON_LENGTH to command.reason.length),
            ),
        )
        return withdrawn
    }

    private fun authorMayCapture(
        actor: MemberActor,
        member: MemberRecord,
    ): Boolean {
        if (member.createdBy != actor.actorId) return false
        val capture =
            guard.branchVisibility(actor.actorId, actor.organisationId, MemberPermissions.CAPTURE)
        return capture.restriction?.contains(member.homeBranchId) ?: true
    }
}
