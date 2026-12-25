package com.finaxis.platform.member.application

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MandateRule
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** The mandate rule and the whole set of signatories a draft member is to hold. */
data class ReplaceMemberSignatoriesCommand(
    val actor: MemberActor,
    val memberId: UUID,
    val rowVersion: Long,
    val mandateRule: MandateRule,
    val signatories: List<MemberSignatoryInput>,
)

/**
 * Replaces a `DRAFT` joint, group or company member's signatories and mandate rule (ADR 0062), by
 * the draft's author, under the member row lock; `member.capture` at the home branch. A signatory
 * is an individual member of the tenant. Whether they are `ACTIVE`, and whether there are enough,
 * is [MemberSignatoryCompleteness]'s, at submission and admission: a draft may be incomplete.
 */
@Service
class MemberSignatoryService(
    private val guard: MemberPermissionGuard,
    private val drafts: MemberDraftLock,
    private val applier: MemberSignatoryApplier,
    private val auditService: AuditService,
    private val changes: MemberChangeRecorder,
) {
    /** Replaces the set and returns the member at its new version. */
    @Transactional
    fun replace(command: ReplaceMemberSignatoriesCommand): MemberRecord {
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
                    MemberAuditActions.SIGNATORIES_REPLACE,
                ),
            )
        val plan = applier.plan(member, command.signatories)
        val applied = applier.apply(member, command.mandateRule, plan, actor.actorId)
        val after = applied.member
        auditService.record(
            MemberAuditCommands.success(
                MemberAuditActions.SIGNATORIES_REPLACE,
                actor.actorId,
                after,
                mapOf(
                    MemberAuditCommands.SIGNATORY_COUNT to plan.wanted.size,
                    MemberAuditCommands.MANDATE_RULE to command.mandateRule.name,
                ),
            ),
        )
        changes.signatoriesReplaced(actor.actorId, member, after, plan.ended, applied.added)
        return after
    }
}
