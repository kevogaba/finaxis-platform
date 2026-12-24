package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MandateRule
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.FreeText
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
    private val members: MemberStore,
    private val signatories: MemberSignatoryStore,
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
        // Trimmed before the rows are compared, so a re-stated role keeps its row.
        val stated =
            command.signatories.map { it.copy(role = FreeText.trim(it.role)) }
        requireAcceptable(member, stated)
        val current = signatories.current(actor.organisationId, member.id)
        val kept =
            current.filter { row ->
                MemberSignatoryInput(row.signatoryMemberId, row.role) in stated
            }
        val ended = current - kept.toSet()
        val keptIds = kept.map { it.signatoryMemberId }.toSet()
        // Ended first: one current row per signatory.
        signatories.end(actor.organisationId, ended.map { it.id }, actor.actorId)
        val added =
            stated
                .filterNot { it.signatoryMemberId in keptIds }
                .map {
                    signatories.insert(actor.organisationId, member.id, it, actor.actorId) to it
                }
        val after = members.setMandateRule(member, command.mandateRule, actor.actorId)
        auditService.record(
            MemberAuditCommands.success(
                MemberAuditActions.SIGNATORIES_REPLACE,
                actor.actorId,
                after,
                mapOf(
                    MemberAuditCommands.SIGNATORY_COUNT to stated.size,
                    MemberAuditCommands.MANDATE_RULE to command.mandateRule.name,
                ),
            ),
        )
        changes.signatoriesReplaced(actor.actorId, member, after, ended, added)
        return after
    }

    private fun requireAcceptable(
        member: MemberRecord,
        stated: List<MemberSignatoryInput>,
    ) {
        if (member.memberType == MemberType.INDIVIDUAL) {
            refuse(MemberErrors.SIGNATORIES_NOT_ALLOWED, "An individual has no signatories.")
        }
        val ids = stated.map { it.signatoryMemberId }.toSet()
        if (stated.any { it.role.isEmpty() }) {
            refuse(MemberErrors.TEXT_BLANK, "A signatory's role is blank.")
        }
        if (ids.size != stated.size) {
            refuse(MemberErrors.SIGNATORY_REPEATED, "A signatory is stated once.")
        }
        // One refusal for an unknown id, another tenant's and a member who is not a person.
        if (!signatories.lockEligible(member.organisationId, ids).containsAll(ids)) {
            refuse(
                MemberErrors.SIGNATORY_NOT_ELIGIBLE,
                "Each signatory must be an individual member of the organisation.",
            )
        }
    }

    private fun refuse(
        code: String,
        detail: String,
    ): Nothing = throw InvalidOperationException(code = code, safeDetail = detail)
}
