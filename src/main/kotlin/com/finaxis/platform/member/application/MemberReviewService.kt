package com.finaxis.platform.member.application

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberEvents
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.MemberStatus
import com.finaxis.platform.member.domain.MemberTransition
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/**
 * The second person's acts on a submitted application (ADR 0062 W2): completing its identity
 * checks, returning, rejecting and approving it. Neither whoever captured it nor anyone who
 * submitted it may while the decision's switch is on (identity verification for completing the
 * checks, applications for the rest), and each refusal of that is recorded `DENIED`; with it off,
 * their act is audited `HIGH` as a self-approval. Return, reject and approve need
 * `member.approve`, completing the checks `member_identity.verify`, at the home branch.
 */
@Service
class MemberReviewService(
    private val guard: MemberPermissionGuard,
    private val applications: MemberApplicationLock,
    private val gate: MemberApprovalGate,
    private val release: MemberApplicationRelease,
    private val stateChange: MemberStateChange,
    private val auditService: AuditService,
) {
    /**
     * Moves a `SUBMITTED` application to `UNDER_REVIEW`, once every identity number a document
     * proves is verified. A joint member has none, so this is a step of its own.
     */
    @Transactional
    fun completeVerification(command: MemberActCommand): MemberRecord {
        val (member, selfApproved) =
            lockedFor(
                command,
                MemberPermissions.IDENTITY_VERIFY,
                MemberAuditActions.COMPLETE_VERIFICATION,
                ApplicationDecision.IDENTITY,
                ExpectedState(
                    command.rowVersion,
                    setOf(MemberStatus.SUBMITTED),
                    MemberErrors.NOT_SUBMITTED,
                    "Only a submitted application's checks are completed.",
                ),
            )
        gate.requireVerified(member)
        val reviewed =
            stateChange.apply(
                command.actor.actorId,
                member,
                MemberMove(MemberTransition.VERIFY, member),
            )
        record(MemberAuditActions.COMPLETE_VERIFICATION, command, reviewed, selfApproved)
        return reviewed
    }

    /** Sends a `SUBMITTED` or `UNDER_REVIEW` application back to its author, with a reason. */
    @Transactional
    fun returnToDraft(command: MemberReasonCommand): MemberRecord {
        val (member, selfApproved) =
            lockedFor(
                command,
                ExpectedState(
                    command.rowVersion,
                    setOf(MemberStatus.SUBMITTED, MemberStatus.UNDER_REVIEW),
                    MemberErrors.NOT_RETURNABLE,
                    "Only a submitted or reviewed application is returned.",
                ),
                MemberAuditActions.RETURN,
            )
        release.returned(command.actor.actorId, member)
        val returned =
            stateChange.apply(
                command.actor.actorId,
                member,
                MemberMove(
                    transition =
                        if (member.status == MemberStatus.SUBMITTED) {
                            MemberTransition.RETURN_UNVERIFIED
                        } else {
                            MemberTransition.RETURN
                        },
                    desired = member,
                    reason = command.reason,
                    event = MemberEvents.APPLICATION_RETURNED,
                ),
            )
        record(MemberAuditActions.RETURN, command, returned, selfApproved)
        return returned
    }

    /** Refuses an application under review for good, with a reason. */
    @Transactional
    fun reject(command: MemberReasonCommand): MemberRecord {
        val (member, selfApproved) =
            lockedFor(command, underReview(command.rowVersion), MemberAuditActions.REJECT)
        release.closed(command.actor.actorId, member)
        val rejected =
            stateChange.apply(
                command.actor.actorId,
                member,
                MemberMove(
                    transition = MemberTransition.REJECT,
                    desired = member,
                    reason = command.reason,
                    event = MemberEvents.APPLICATION_REJECTED,
                ),
            )
        record(MemberAuditActions.REJECT, command, rejected, selfApproved)
        return rejected
    }

    /**
     * Accepts an application under review. Not a full re-run of the submission: the identity
     * numbers must still be verified, nothing may have expired and the home branch must be active.
     */
    @Transactional
    fun approve(command: MemberActCommand): MemberRecord {
        val (member, selfApproved) =
            lockedFor(
                command,
                MemberPermissions.APPROVE,
                MemberAuditActions.APPROVE,
                ApplicationDecision.APPLICATION,
                underReview(command.rowVersion),
            )
        gate.requireStillApprovable(member)
        val approved =
            stateChange.apply(
                command.actor.actorId,
                member,
                MemberMove(
                    MemberTransition.APPROVE,
                    member,
                    event = MemberEvents.APPLICATION_APPROVED,
                ),
            )
        record(MemberAuditActions.APPROVE, command, approved, selfApproved)
        return approved
    }

    private fun underReview(rowVersion: Long) =
        ExpectedState(
            rowVersion,
            setOf(MemberStatus.UNDER_REVIEW),
            MemberErrors.NOT_UNDER_REVIEW,
            "Only an application under review is decided.",
        )

    private fun lockedFor(
        command: MemberReasonCommand,
        expected: ExpectedState,
        action: String,
    ): Pair<MemberRecord, Boolean> =
        lockedFor(
            MemberActCommand(command.actor, command.memberId, command.rowVersion),
            MemberPermissions.APPROVE,
            action,
            ApplicationDecision.APPLICATION,
            expected,
        )

    /** The locked member, and whether its own maker is acting, the switch being off. */
    private fun lockedFor(
        command: MemberActCommand,
        permission: String,
        action: String,
        decision: ApplicationDecision,
        expected: ExpectedState,
    ): Pair<MemberRecord, Boolean> {
        val actor = command.actor
        val visibility =
            guard.mutationBranchVisibility(actor.actorId, actor.organisationId, permission)
        val member = applications.lock(actor, visibility, command.memberId)
        val selfApproved = applications.requireSecondPerson(actor, member, action, decision)
        applications.requireState(member, expected)
        return member to selfApproved
    }

    private fun record(
        action: String,
        command: MemberActCommand,
        member: MemberRecord,
        selfApproved: Boolean,
    ) {
        auditService.record(
            MemberAuditCommands.success(
                action,
                command.actor.actorId,
                member,
                selfApprovalFacts(selfApproved),
            ),
        )
    }

    private fun record(
        action: String,
        command: MemberReasonCommand,
        member: MemberRecord,
        selfApproved: Boolean,
    ) {
        auditService.record(
            MemberAuditCommands.success(
                action,
                command.actor.actorId,
                member,
                mapOf(MemberAuditCommands.REASON_LENGTH to command.reason.length) +
                    selfApprovalFacts(selfApproved),
            ),
        )
    }
}
