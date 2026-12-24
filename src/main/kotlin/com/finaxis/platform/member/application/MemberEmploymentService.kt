package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberPermissions
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** The whole set of employments a draft member is to hold. */
data class ReplaceMemberEmploymentsCommand(
    val actor: MemberActor,
    val memberId: UUID,
    val rowVersion: Long,
    val employments: List<MemberEmploymentInput>,
)

/**
 * Replaces a `DRAFT` member's employments (#540, ADR 0062 P15), by the draft's author, under the
 * member row lock; `member.capture` at the home branch. An unchanged employment keeps its row, any
 * other current row is ended. A payroll number is one employment's per employer on each day,
 * ended rows aside; the refusal names no other member and is recorded `DENIED`, since it answers
 * whether a number is registered.
 *
 * The write records its audit row (a count) and its masked change-log rows in the same transaction.
 */
@Service
class MemberEmploymentService(
    private val guard: MemberPermissionGuard,
    private val drafts: MemberDraftLock,
    private val employments: MemberEmploymentStore,
    private val rules: MemberEmploymentRules,
    private val auditService: AuditService,
    private val changes: MemberChangeRecorder,
) {
    /** Replaces the set and returns the member at its new version. */
    @Transactional
    fun replace(command: ReplaceMemberEmploymentsCommand): MemberRecord {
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
                    MemberAuditActions.EMPLOYMENTS_REPLACE,
                ),
            )
        val wanted = rules.prepare(member, command.employments)
        val current = employments.currentIndexes(actor.organisationId, member.id)
        val ended = current.filter { row -> wanted.none(row::states) }
        val added = wanted.filter { employment -> current.none { it.states(employment) } }
        rules.requireEmployersTakeThem(actor.organisationId, added, ended)
        // Ended first: an amended period must not overlap the row it replaces.
        employments.end(actor.organisationId, ended.map { it.id }, actor.actorId)
        val addedRows = added.map { insert(actor, member, it) to it }
        val after = drafts.touch(member, actor.actorId)
        auditService.record(
            MemberAuditCommands.success(
                MemberAuditActions.EMPLOYMENTS_REPLACE,
                actor.actorId,
                after,
                mapOf(MemberAuditCommands.EMPLOYMENT_COUNT to wanted.size),
            ),
        )
        changes.employmentsReplaced(actor.actorId, after, ended, addedRows)
        return after
    }

    private fun insert(
        actor: MemberActor,
        member: MemberRecord,
        employment: NewMemberEmployment,
    ): UUID =
        try {
            employments.insert(actor.organisationId, member.id, employment, actor.actorId)
        } catch (ex: DataIntegrityViolationException) {
            if (PAYROLL_EXCLUSION !in ex.mostSpecificCause.message.orEmpty()) throw ex
            auditService.recordIndependently(
                MemberAuditCommands.denied(
                    MemberAuditActions.EMPLOYMENTS_REPLACE,
                    actor.actorId,
                    member,
                    MemberErrors.PAYROLL_NUMBER_DUPLICATE,
                ),
            )
            throw ConflictException(
                code = MemberErrors.PAYROLL_NUMBER_DUPLICATE,
                safeDetail = "A payroll number is already registered for that employer.",
                cause = ex,
            )
        }

    private companion object {
        const val PAYROLL_EXCLUSION = "ex_member_employment_payroll"
    }
}
