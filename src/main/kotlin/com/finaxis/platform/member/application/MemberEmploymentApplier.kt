package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.audit.AuditService
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** What replacing a member's employments with [wanted] would do. */
data class EmploymentPlan(
    val wanted: List<NewMemberEmployment>,
    val ended: List<StoredEmployment>,
    val added: List<NewMemberEmployment>,
)

/**
 * Replaces a member's employment rows. It checks no permission and no state: the caller holds the
 * member row lock and records the audit and change-log rows of the write. A payroll number already
 * held names no other member and is recorded `DENIED` here.
 */
@Component
class MemberEmploymentApplier(
    private val employments: MemberEmploymentStore,
    private val rules: MemberEmploymentRules,
    private val auditService: AuditService,
) {
    /**
     * Checks [inputs] and compares them with what [member] holds. The employers of new rows are
     * locked `FOR SHARE`. It writes no member row.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun plan(
        member: MemberRecord,
        inputs: List<MemberEmploymentInput>,
    ): EmploymentPlan {
        val wanted = rules.prepare(member, inputs)
        val current = employments.currentIndexes(member.organisationId, member.id)
        val ended = current.filter { row -> wanted.none(row::states) }
        val added = wanted.filter { employment -> current.none { it.states(employment) } }
        rules.requireEmployersTakeThem(member.organisationId, wanted, added, ended)
        return EmploymentPlan(wanted, ended, added)
    }

    /**
     * Writes [plan] and returns the new rows with their ids. [refusalAction] is the audit action
     * of a refused payroll number.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun apply(
        member: MemberRecord,
        plan: EmploymentPlan,
        actorId: UUID,
        refusalAction: String,
    ): List<Pair<UUID, NewMemberEmployment>> {
        // Ended first: an amended period must not overlap the row it replaces.
        employments.end(member.organisationId, plan.ended.map { it.id }, actorId)
        return plan.added.map { new ->
            val field = rules.entry(plan.wanted.indexOfFirst { it === new })
            insert(member, new, actorId, refusalAction, field) to new
        }
    }

    private fun insert(
        member: MemberRecord,
        employment: NewMemberEmployment,
        actorId: UUID,
        refusalAction: String,
        field: String,
    ): UUID =
        try {
            employments.insert(member.organisationId, member.id, employment, actorId)
        } catch (ex: DataIntegrityViolationException) {
            if (PAYROLL_EXCLUSION !in ex.mostSpecificCause.message.orEmpty()) throw ex
            auditService.recordIndependently(
                MemberAuditCommands.denied(
                    refusalAction,
                    actorId,
                    member,
                    MemberErrors.PAYROLL_NUMBER_DUPLICATE,
                ),
            )
            throw ConflictException(
                code = MemberErrors.PAYROLL_NUMBER_DUPLICATE,
                safeDetail = "A payroll number is already registered for that employer.",
                cause = ex,
                field = field,
            )
        }

    private companion object {
        const val PAYROLL_EXCLUSION = "ex_member_employment_payroll"
    }
}
