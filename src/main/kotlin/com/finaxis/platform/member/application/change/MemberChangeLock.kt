package com.finaxis.platform.member.application.change

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.MemberAuditCommands
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.MemberSignatoryStore
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.application.query.unseenMember
import com.finaxis.platform.member.domain.ChangeSection
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.MemberRevisionStatus
import org.springframework.stereotype.Component
import java.util.UUID

/** A change with its member, both as read or locked for one act. */
data class ChangeInHand(
    val member: MemberRecord,
    val revision: MemberRevision,
)

/**
 * What every act on a change holds first: the member row, then the change row. An approval takes
 * the signatories' member rows between the two ([lockForApproval]). The member is found by the
 * authorised combined lookup (ADR 0030 point 6): where the caller may act is learnt before the
 * row is read, so an unknown id and a member of another branch are refused alike.
 */
@Component
class MemberChangeLock(
    private val guard: MemberPermissionGuard,
    private val members: MemberStore,
    private val revisions: MemberRevisionStore,
    private val signatories: MemberSignatoryStore,
    private val auditService: AuditService,
    private val secondPerson: MemberChangeSecondPerson,
) {
    /** Locks the member for whoever holds [permission] at their home branch. */
    fun lockMember(
        actorId: UUID,
        organisationId: UUID,
        permission: String,
        memberId: UUID,
    ): MemberRecord = member(actorId, organisationId, permission, memberId, lock = true)

    /** The member and their change, both locked `FOR UPDATE`, in that order. */
    fun lock(
        command: MemberChangeActCommand,
        permission: String,
    ): ChangeInHand = inHand(command, permission, lock = true)

    /**
     * As [lock], holding between the two rows the member rows of the signatories the member has
     * and the change names, `FOR SHARE`. Erasing a signatory locks their row before the changes
     * that name them, so an approval that took the change first would deadlock with it.
     */
    fun lockForApproval(
        command: MemberChangeActCommand,
        permission: String,
    ): ChangeInHand {
        val actor = command.actor
        val member =
            member(actor.actorId, actor.organisationId, permission, command.memberId, lock = true)
        val seen =
            revisions.find(actor.organisationId, member.id, command.changeId)
                ?: throw ResourceNotFoundException()
        if (ChangeSection.SIGNATORIES in seen.sections) lockSignatories(member, seen)
        val revision =
            revisions.lock(actor.organisationId, member.id, command.changeId)
                ?: throw ResourceNotFoundException()
        return ChangeInHand(member, revision)
    }

    private fun lockSignatories(
        member: MemberRecord,
        revision: MemberRevision,
    ) {
        val stated =
            revisions
                .payload(member.organisationId, revision.id)
                ?.signatories
                ?.after
                ?.signatories
                .orEmpty()
                .map { it.memberId }
        val held =
            signatories
                .current(member.organisationId, member.id)
                .map { it.signatoryMemberId }
        // One statement, so the rows are taken in id order.
        signatories.lockEligible(member.organisationId, (held + stated).toSet())
    }

    /**
     * As [lock], without the locks: for a write that stores a file before any row lock
     * ([com.finaxis.platform.common.documents.DocumentStore]). It decides nothing for good.
     */
    fun preview(
        command: MemberChangeActCommand,
        permission: String,
    ): ChangeInHand = inHand(command, permission, lock = false)

    /** Refuses a change that is decided, or written since the caller read it. */
    fun requirePending(
        revision: MemberRevision,
        rowVersion: Long,
    ) {
        if (revision.status != MemberRevisionStatus.PENDING) {
            throw ConflictException(
                code = MemberErrors.CHANGE_NOT_PENDING,
                safeDetail = "The change is no longer pending.",
            )
        }
        if (revision.rowVersion != rowVersion) {
            throw ConflictException(
                code = MemberErrors.CHANGE_STALE,
                safeDetail = "The change was written since it was read.",
            )
        }
    }

    /** Refuses anyone but the proposer, recording the refusal of [action]. */
    fun requireProposer(
        actorId: UUID,
        hand: ChangeInHand,
        action: String,
    ) {
        if (hand.revision.proposedBy == actorId) return
        deny(actorId, hand, action, MemberErrors.CHANGE_NOT_PROPOSER)
        throw ForbiddenOperationException(
            code = MemberErrors.CHANGE_NOT_PROPOSER,
            safeDetail = "Only the person who proposed a change may do that to it.",
        )
    }

    /**
     * False for a second person. The proposer is refused as the decider, recording the refusal
     * of [action], unless the tenant's switch is off; then true: a self-approval, audited `HIGH`
     * by the caller. Call inside the act's write transaction.
     */
    fun requireSecondPerson(
        actorId: UUID,
        hand: ChangeInHand,
        action: String,
    ): Boolean {
        if (hand.revision.proposedBy != actorId) return false
        if (!secondPerson.requiredBy(hand.member.organisationId)) return true
        deny(actorId, hand, action, MemberErrors.CHANGE_CHECKER_IS_PROPOSER)
        throw ForbiddenOperationException(
            code = MemberErrors.CHANGE_CHECKER_IS_PROPOSER,
            safeDetail = "A change is decided by a second person.",
        )
    }

    /** Records a refused [action] on the change; the row survives the caller's rollback. */
    fun deny(
        actorId: UUID,
        hand: ChangeInHand,
        action: String,
        refusalCode: String,
    ) {
        auditService.recordIndependently(
            MemberAuditCommands.denied(
                action,
                actorId,
                hand.member,
                refusalCode,
                changeAuditFacts(hand.revision),
            ),
        )
    }

    private fun inHand(
        command: MemberChangeActCommand,
        permission: String,
        lock: Boolean,
    ): ChangeInHand {
        val actor = command.actor
        val member =
            member(actor.actorId, actor.organisationId, permission, command.memberId, lock)
        val revision =
            if (lock) {
                revisions.lock(actor.organisationId, member.id, command.changeId)
            } else {
                revisions.find(actor.organisationId, member.id, command.changeId)
            }
        return ChangeInHand(member, revision ?: throw ResourceNotFoundException())
    }

    private fun member(
        actorId: UUID,
        organisationId: UUID,
        permission: String,
        memberId: UUID,
        lock: Boolean,
    ): MemberRecord {
        val visibility = guard.mutationBranchVisibility(actorId, organisationId, permission)
        // Both codes are held somewhere, or the guard refused; no branch holds the two.
        if (visibility.isNone) throw MissingPermissionException(MemberPermissions.VIEW)
        return if (lock) {
            members.lock(organisationId, memberId, visibility.restriction)
        } else {
            members.find(organisationId, memberId, visibility.restriction)
        } ?: throw unseenMember(visibility)
    }
}

/** Which change an act was on: ids, names and the state, never a value. */
fun changeAuditFacts(revision: MemberRevision): Map<String, Any> =
    mapOf(
        MemberAuditCommands.CHANGE_ID to revision.id.toString(),
        MemberAuditCommands.CHANGE_SECTIONS to revision.sections.joinToString(",") { it.name },
        MemberAuditCommands.CHANGE_STATUS to revision.status.name,
    )
