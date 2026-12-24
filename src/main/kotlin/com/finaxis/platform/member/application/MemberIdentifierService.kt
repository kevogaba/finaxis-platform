package com.finaxis.platform.member.application

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** The whole set of identifiers a draft member is to hold. */
data class ReplaceMemberIdentifiersCommand(
    val actor: MemberActor,
    val memberId: UUID,
    val rowVersion: Long,
    val identifiers: List<MemberIdentifierInput>,
)

/**
 * Replaces a `DRAFT` member's identifiers (ADR 0062 D4, P4), by the draft's author, under the
 * member row lock; `member.capture` at the home branch. An unchanged identifier keeps its row, any
 * other current row is superseded. Values are not compared with other members' here, which would
 * let any capturer probe who is registered: they become live, and are refused as duplicates, at
 * submission (ADR 0062 W2).
 *
 * The write records its audit row (a count) and its masked change-log rows in the same transaction.
 */
@Service
class MemberIdentifierService(
    private val guard: MemberPermissionGuard,
    private val drafts: MemberDraftLock,
    private val applier: MemberIdentifierApplier,
    private val auditService: AuditService,
    private val changes: MemberChangeRecorder,
) {
    /** Replaces the set and returns the member at its new version. */
    @Transactional
    fun replace(command: ReplaceMemberIdentifiersCommand): MemberRecord {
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
                    MemberAuditActions.IDENTIFIERS_REPLACE,
                ),
            )
        val plan = applier.plan(member, command.identifiers)
        val added = applier.apply(member, plan, actor.actorId)
        val after = drafts.touch(member, actor.actorId)
        auditService.record(
            MemberAuditCommands.success(
                MemberAuditActions.IDENTIFIERS_REPLACE,
                actor.actorId,
                after,
                mapOf(MemberAuditCommands.IDENTIFIER_COUNT to plan.wanted.size),
            ),
        )
        changes.identifiersReplaced(actor.actorId, after, plan.ended, added)
        return after
    }
}
