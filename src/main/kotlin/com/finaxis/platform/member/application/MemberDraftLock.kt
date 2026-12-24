package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MemberBranchVisibility
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.application.query.unseenMember
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.MemberStatus
import org.springframework.stereotype.Component
import java.util.UUID

/** Which draft a write is about to change. */
data class DraftToChange(
    val memberId: UUID,
    val rowVersion: Long,
    /** The audit action of a refusal. */
    val action: String,
)

/** What every change to a draft holds first: the member row, and the right to change it. */
@Component
class MemberDraftLock(
    private val members: MemberStore,
    private val auditService: AuditService,
) {
    /**
     * Locks the member row and refuses unless the actor captured it, it is a `DRAFT` and the
     * version is current. The authorised combined lookup (ADR 0030 point 6): [visibility], where
     * the caller may capture, is learnt before the row is read, so an unknown id and a member of
     * another branch are refused alike.
     */
    fun lock(
        actor: MemberActor,
        visibility: MemberBranchVisibility,
        draft: DraftToChange,
    ): MemberRecord {
        // Both codes are held somewhere, or the guard refused; no branch holds the two.
        if (visibility.isNone) throw MissingPermissionException(MemberPermissions.VIEW)
        val member =
            members.lock(actor.organisationId, draft.memberId, visibility.restriction)
                ?: throw unseenMember(visibility)
        requireWritable(actor, member, draft)
        return member
    }

    /**
     * As [lock], without the lock: for a write that must do work, such as storing a file, before
     * any row lock. It decides nothing for good; the caller locks and checks again.
     */
    fun preview(
        actor: MemberActor,
        visibility: MemberBranchVisibility,
        draft: DraftToChange,
    ) {
        if (visibility.isNone) throw MissingPermissionException(MemberPermissions.VIEW)
        val member =
            members.find(actor.organisationId, draft.memberId, visibility.restriction)
                ?: throw unseenMember(visibility)
        requireWritable(actor, member, draft)
    }

    private fun requireWritable(
        actor: MemberActor,
        member: MemberRecord,
        draft: DraftToChange,
    ) {
        requireAuthor(actor, member, draft.action)
        requireCurrentDraft(member, draft.rowVersion)
    }

    private fun requireCurrentDraft(
        member: MemberRecord,
        rowVersion: Long,
    ) {
        member.requireNotErased()
        if (member.status != MemberStatus.DRAFT) {
            throw ConflictException(
                code = MemberErrors.NOT_DRAFT,
                safeDetail = "Only a draft member can be amended.",
            )
        }
        if (member.rowVersion != rowVersion) {
            throw ConflictException(
                code = MemberErrors.STALE,
                safeDetail = "The member changed since it was read.",
            )
        }
    }

    /** Bumps the version of the locked [member] for a change that is not to its own row. */
    fun touch(
        member: MemberRecord,
        actorId: UUID,
    ): MemberRecord = members.touch(member, actorId)

    private fun requireAuthor(
        actor: MemberActor,
        member: MemberRecord,
        action: String,
    ) {
        if (member.createdBy == actor.actorId) return
        auditService.recordIndependently(
            MemberAuditCommands.denied(action, actor.actorId, member, MemberErrors.NOT_AUTHOR),
        )
        throw ForbiddenOperationException(
            code = MemberErrors.NOT_AUTHOR,
            safeDetail = "Only the person who captured a draft member may amend it.",
        )
    }
}
