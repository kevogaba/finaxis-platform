package com.finaxis.platform.member.application.change

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.MemberAuditCommands
import com.finaxis.platform.member.application.MemberDocumentStore
import com.finaxis.platform.member.application.MemberDraftRules
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.requireNotErased
import com.finaxis.platform.member.application.selfApprovalFacts
import com.finaxis.platform.member.domain.CHANGEABLE_STATUSES
import com.finaxis.platform.member.domain.ChangeSection
import com.finaxis.platform.member.domain.ERASED_TEXT
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberDocumentStatus
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.MemberRevisionStatus
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Ends the files of a change that will not be applied: rows `REMOVED`, objects purged. */
@Component
class MemberChangeDocuments(
    private val documents: MemberDocumentStore,
    private val files: DocumentStore,
) {
    /** Discards every file proposed with the change [changeId]. */
    fun discard(
        organisationId: UUID,
        changeId: UUID,
        actorId: UUID,
    ) {
        val held = documents.proposed(organisationId, changeId)
        documents.endProposed(
            organisationId,
            held.map { it.id },
            MemberDocumentStatus.REMOVED,
            actorId,
        )
        held.forEach { files.requestPurge(organisationId, it.storedObjectId, actorId) }
    }
}

/**
 * Proposes, withdraws and rejects a change to an admitted member (ADR 0062 P12). The member's data
 * does not change here: the values wait in `member_revision` for a second person. Every act holds
 * the member row lock, so a member has at most one pending change.
 */
@Service
@Suppress("LongParameterList") // The collaborators of three acts; each is used directly.
class MemberChangeService(
    private val guard: MemberPermissionGuard,
    private val locks: MemberChangeLock,
    private val revisions: MemberRevisionStore,
    private val sections: MemberChangeSections,
    private val rules: MemberDraftRules,
    private val files: MemberChangeDocuments,
    private val auditService: AuditService,
) {
    /**
     * Records a proposed change. Needs `member.capture` at the home branch, and at the new one
     * for a move; the proposer need not have captured the member.
     */
    @Transactional
    fun propose(command: ProposeMemberChangeCommand): MemberRevision {
        val actor = command.actor
        val member =
            locks.lockMember(
                actor.actorId,
                actor.organisationId,
                MemberPermissions.CAPTURE,
                command.memberId,
            )
        requireChangeable(member, command.rowVersion)
        requireNonePending(member)
        command.proposal.homeBranchId?.takeIf { it != member.homeBranchId }?.let {
            guard.requireBranchPermission(
                actor.actorId,
                actor.organisationId,
                it,
                MemberPermissions.CAPTURE,
            )
            rules.requireActiveBranch(actor.organisationId, it)
        }
        val (payload, stated) = valuesOf(actor.actorId, member, command.proposal)
        val revision =
            revisions.insert(
                NewMemberRevision(
                    id = uuidV7(),
                    organisationId = actor.organisationId,
                    memberId = member.id,
                    sections = stated,
                    baseRowVersion = member.rowVersion,
                    proposedBy = actor.actorId,
                    payload = payload,
                ),
            )
        record(MemberAuditActions.CHANGE_PROPOSE, actor.actorId, member, revision)
        return revision
    }

    /**
     * The values of [proposal] and the sections it states, or `member.change_empty`: for no
     * section at all, or one that states what the member holds. The refusal tells whether a
     * guessed masked value is the held one, so it is audited, apart from the rolled-back
     * transaction, with ids and section names only.
     */
    private fun valuesOf(
        actorId: UUID,
        member: MemberRecord,
        proposal: MemberChangeProposal,
    ): Pair<MemberChangePayload, List<ChangeSection>> {
        val proposed = sections.payload(member, proposal)
        // Before the comparison is answered: a length refusal must not depend on it.
        revisions.requireFits(proposed.payload)
        val stated = proposed.payload.sections(proposal.documents)
        if (stated.isNotEmpty() && !proposed.unchanged) return proposed.payload to stated
        auditService.recordIndependently(
            MemberAuditCommands.denied(
                MemberAuditActions.CHANGE_PROPOSE,
                actorId,
                member,
                MemberErrors.CHANGE_EMPTY,
                mapOf(MemberAuditCommands.CHANGE_SECTIONS to stated.joinToString(",") { it.name }),
            ),
        )
        throw InvalidOperationException(
            code = MemberErrors.CHANGE_EMPTY,
            safeDetail =
                "State at least one section, and no section that states what the member holds.",
        )
    }

    /** Takes back a pending change, by its proposer, and destroys its files. */
    @Transactional
    fun withdraw(command: MemberChangeActCommand): MemberRevision {
        val actorId = command.actor.actorId
        val hand = locks.lock(command, MemberPermissions.CAPTURE)
        locks.requirePending(hand.revision, command.rowVersion)
        locks.requireProposer(actorId, hand, MemberAuditActions.CHANGE_WITHDRAW)
        return end(
            hand,
            MemberRevisionDecision(MemberRevisionStatus.WITHDRAWN, actorId),
            MemberAuditActions.CHANGE_WITHDRAW,
        )
    }

    /**
     * Refuses a pending change for good, by a second person (the proposer too while the switch is
     * off, audited `HIGH`) with `member_change.approve` at the home branch, and at the new one for
     * a move, and destroys its files. A change left pending when its member was erased is still
     * closed, but no text is kept for it.
     */
    @Transactional
    fun reject(command: RejectMemberChangeCommand): MemberRevision {
        val act = command.act
        val actorId = act.actor.actorId
        val hand = locks.lock(act, MemberPermissions.CHANGE_APPROVE)
        requireAtNewBranch(act, hand.revision)
        locks.requirePending(hand.revision, act.rowVersion)
        val ownChange =
            locks.requireSecondPerson(actorId, hand, MemberAuditActions.CHANGE_REJECT)
        val kept = if (hand.member.erasedAt != null) ERASED_TEXT else command.reason
        return end(
            hand,
            MemberRevisionDecision(MemberRevisionStatus.REJECTED, actorId, kept),
            MemberAuditActions.CHANGE_REJECT,
            mapOf(MemberAuditCommands.REASON_LENGTH to command.reason.length) +
                selfApprovalFacts(ownChange),
        )
    }

    private fun end(
        hand: ChangeInHand,
        decision: MemberRevisionDecision,
        action: String,
        facts: Map<String, Any> = emptyMap(),
    ): MemberRevision {
        files.discard(hand.member.organisationId, hand.revision.id, decision.actorId)
        val ended = revisions.decide(hand.revision, decision)
        record(action, decision.actorId, hand.member, ended, facts)
        return ended
    }

    private fun requireAtNewBranch(
        command: MemberChangeActCommand,
        revision: MemberRevision,
    ) {
        if (ChangeSection.HOME_BRANCH !in revision.sections) return
        val organisationId = command.actor.organisationId
        val move = revisions.payload(organisationId, revision.id)?.homeBranch ?: return
        guard.requireBranchPermission(
            command.actor.actorId,
            organisationId,
            move.after,
            MemberPermissions.CHANGE_APPROVE,
        )
    }

    private fun requireChangeable(
        member: MemberRecord,
        rowVersion: Long,
    ) {
        member.requireNotErased()
        if (member.status !in CHANGEABLE_STATUSES) {
            throw ConflictException(
                code = MemberErrors.CHANGE_NOT_ALLOWED,
                safeDetail =
                    "Only an active, dormant, suspended or exiting member is changed.",
            )
        }
        if (member.rowVersion != rowVersion) {
            throw ConflictException(
                code = MemberErrors.STALE,
                safeDetail = "The member changed since it was read.",
            )
        }
    }

    /** Under the member row lock, so nobody else can propose between this and the insert. */
    private fun requireNonePending(member: MemberRecord) {
        if (revisions.pendingId(member.organisationId, member.id) != null) {
            throw ConflictException(
                code = MemberErrors.CHANGE_PENDING,
                safeDetail = "The member already has a pending change.",
            )
        }
    }

    private fun record(
        action: String,
        actorId: UUID,
        member: MemberRecord,
        revision: MemberRevision,
        facts: Map<String, Any> = emptyMap(),
    ) {
        auditService.record(
            MemberAuditCommands.success(
                action,
                actorId,
                member,
                changeAuditFacts(revision) + facts,
            ),
        )
    }
}
