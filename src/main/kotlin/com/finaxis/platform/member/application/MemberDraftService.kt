package com.finaxis.platform.member.application

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** What a caller states about a member at capture or amendment. */
data class MemberDraft(
    val homeBranchId: UUID,
    val preferredLanguage: String?,
    /** Stated for an individual only. */
    val person: MemberPerson?,
    val addresses: List<MemberAddress>,
    /** The name of a joint, group or company member; an individual's is made of their names. */
    val name: String? = null,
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
    private val drafts: MemberDraftLock,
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
        rules.requireAdmittedType(actor.organisationId, command.memberType)
        rules.requireActiveBranch(actor.organisationId, command.draft.homeBranchId)
        val member =
            members.insert(
                NewMember(
                    organisationId = actor.organisationId,
                    memberType = command.memberType,
                    details =
                        rules.detailsOf(
                            actor.organisationId,
                            command.memberType,
                            command.draft,
                        ),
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
        val visibility =
            guard.mutationBranchVisibility(
                actor.actorId,
                actor.organisationId,
                MemberPermissions.CAPTURE,
            )
        val before =
            drafts.lock(
                actor,
                visibility,
                DraftToChange(command.memberId, command.rowVersion, MemberAuditActions.AMEND),
            )
        val branch = command.draft.homeBranchId
        if (branch != before.homeBranchId) {
            requireCaptureAt(actor, branch)
            rules.requireActiveBranch(actor.organisationId, branch)
        }
        val after =
            members.replace(
                before,
                rules.detailsOf(actor.organisationId, before.memberType, command.draft),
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
