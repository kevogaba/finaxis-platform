package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.application.query.unseenMember
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.MemberStatus
import com.finaxis.platform.member.domain.MemberType
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** What a caller states about a member at capture or amendment. */
data class MemberDraft(
    val homeBranchId: UUID,
    val preferredLanguage: String?,
    val person: MemberPerson,
    val addresses: List<MemberAddress>,
)

/** A new draft member. */
data class CaptureMemberCommand(
    val actor: MemberActor,
    val memberType: MemberType,
    val draft: MemberDraft,
)

/** A full replacement of a draft member; the member type is not amendable. */
data class AmendMemberCommand(
    val actor: MemberActor,
    val memberId: UUID,
    val rowVersion: Long,
    val draft: MemberDraft,
)

/**
 * Capture and amendment of a `DRAFT` member (ADR 0062 W2, P15). Capture needs `member.capture` at
 * the home branch; it allocates no number and writes no transition-log row. Only the author amends
 * (a refusal is audited `DENIED`), only while `DRAFT`, and a move of the home branch needs the
 * permission at both branches. The member row is locked before it is changed (lock order: member
 * row, `SACCO_MEMBER` counter, `JOURNAL` counter).
 *
 * Each write records its audit row and its masked change-log rows in the same transaction.
 */
@Service
class MemberDraftService(
    private val guard: MemberPermissionGuard,
    private val members: MemberStore,
    private val rules: MemberDraftRules,
    private val auditService: AuditService,
    private val changes: MemberChangeRecorder,
) {
    /** Captures a `DRAFT` member. */
    @Transactional
    fun capture(command: CaptureMemberCommand): MemberRecord {
        val actor = command.actor
        requireCaptureAt(actor, command.draft.homeBranchId)
        if (command.memberType != MemberType.INDIVIDUAL) {
            throw InvalidOperationException(
                code = MemberErrors.MEMBER_TYPE_NOT_SUPPORTED,
                safeDetail = "Only an INDIVIDUAL member can be captured.",
            )
        }
        rules.requireActiveBranch(actor.organisationId, command.draft.homeBranchId)
        val member =
            members.insert(
                NewMember(
                    organisationId = actor.organisationId,
                    memberType = command.memberType,
                    details = rules.detailsOf(actor.organisationId, command.draft),
                    createdBy = actor.actorId,
                ),
            )
        auditService.record(
            MemberAuditCommands.success(MemberAuditActions.CAPTURE, actor.actorId, member),
        )
        changes.captured(actor.actorId, member)
        return member
    }

    /** Replaces a `DRAFT` member's details, by their author. */
    @Transactional
    fun amend(command: AmendMemberCommand): MemberRecord {
        val actor = command.actor
        val before = lockAmendable(actor, command.memberId)
        requireAuthor(actor, before)
        if (before.status != MemberStatus.DRAFT) {
            throw ConflictException(
                code = MemberErrors.NOT_DRAFT,
                safeDetail = "Only a draft member can be amended.",
            )
        }
        if (before.rowVersion != command.rowVersion) {
            throw ConflictException(
                code = MemberErrors.STALE,
                safeDetail = "The member changed since it was read.",
            )
        }
        val branch = command.draft.homeBranchId
        if (branch != before.homeBranchId) {
            requireCaptureAt(actor, branch)
            rules.requireActiveBranch(actor.organisationId, branch)
        }
        val after =
            members.replace(
                before,
                rules.detailsOf(actor.organisationId, command.draft),
                actor.actorId,
            )
        auditService.record(
            MemberAuditCommands.success(
                MemberAuditActions.AMEND,
                actor.actorId,
                after,
                if (branch == before.homeBranchId) {
                    emptyMap()
                } else {
                    mapOf(
                        MemberAuditCommands.PREVIOUS_HOME_BRANCH_ID to
                            before.homeBranchId.toString(),
                    )
                },
            ),
        )
        changes.amended(actor.actorId, before, after)
        return after
    }

    /**
     * The authorised combined lookup (ADR 0030 point 6): where the caller may capture is learnt
     * before the row is read, so an unknown id and a member of another branch are refused alike.
     */
    private fun lockAmendable(
        actor: MemberActor,
        memberId: UUID,
    ): MemberRecord {
        val visibility =
            guard.mutationBranchVisibility(
                actor.actorId,
                actor.organisationId,
                MemberPermissions.CAPTURE,
            )
        // Both codes are held somewhere, or the guard refused; no branch holds the two.
        if (visibility.isNone) throw MissingPermissionException(MemberPermissions.VIEW)
        return members.lock(actor.organisationId, memberId, visibility.restriction)
            ?: throw unseenMember(visibility)
    }

    private fun requireAuthor(
        actor: MemberActor,
        member: MemberRecord,
    ) {
        if (member.createdBy == actor.actorId) return
        auditService.recordIndependently(
            MemberAuditCommands.denied(
                MemberAuditActions.AMEND,
                actor.actorId,
                member,
                MemberErrors.NOT_AUTHOR,
            ),
        )
        throw ForbiddenOperationException(
            code = MemberErrors.NOT_AUTHOR,
            safeDetail = "Only the person who captured a draft member may amend it.",
        )
    }

    private fun requireCaptureAt(
        actor: MemberActor,
        branchId: UUID,
    ) {
        guard.requireBranchPermission(
            actor.actorId,
            actor.organisationId,
            branchId,
            MemberPermissions.CAPTURE,
        )
    }
}
