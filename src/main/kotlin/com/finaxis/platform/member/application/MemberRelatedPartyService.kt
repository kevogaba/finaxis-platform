package com.finaxis.platform.member.application

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.RelatedParty
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** The whole set of next of kin, nominees and beneficiaries a draft member is to have. */
data class ReplaceRelatedPartiesCommand(
    val actor: MemberActor,
    val memberId: UUID,
    val rowVersion: Long,
    val parties: List<RelatedParty>,
)

/**
 * Replaces a `DRAFT` member's related parties (#539), by the draft's author, under the member row
 * lock; `member.capture` at the home branch. A party stated exactly as it is keeps its row; any
 * other current row is ended. The set may be incomplete for submission, which
 * [MemberRelatedPartyCompleteness] checks, but never breaks a rule of its own.
 *
 * The write records its audit row (a count) and its masked change-log rows in the same transaction.
 */
@Service
class MemberRelatedPartyService(
    private val guard: MemberPermissionGuard,
    private val drafts: MemberDraftLock,
    private val applier: MemberRelatedPartyApplier,
    private val auditService: AuditService,
    private val changes: MemberChangeRecorder,
) {
    /** Replaces the set and returns the member at its new version. */
    @Transactional
    fun replace(command: ReplaceRelatedPartiesCommand): MemberRecord {
        val actor = command.actor
        val visibility =
            guard.mutationBranchVisibility(
                actor.actorId,
                actor.organisationId,
                MemberPermissions.CAPTURE,
            )
        val member =
            drafts.lock(
                actor,
                visibility,
                DraftToChange(
                    command.memberId,
                    command.rowVersion,
                    MemberAuditActions.RELATED_PARTIES_REPLACE,
                ),
            )
        val plan = applier.plan(member, command.parties)
        val added = applier.apply(member, plan, actor.actorId)
        val after = drafts.touch(member, actor.actorId)
        auditService.record(
            MemberAuditCommands.success(
                MemberAuditActions.RELATED_PARTIES_REPLACE,
                actor.actorId,
                after,
                mapOf(MemberAuditCommands.RELATED_PARTY_COUNT to plan.wanted.size),
            ),
        )
        changes.relatedPartiesReplaced(actor.actorId, after, plan.ended, added)
        return after
    }
}
