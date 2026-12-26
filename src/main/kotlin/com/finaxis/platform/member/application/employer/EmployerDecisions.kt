package com.finaxis.platform.member.application.employer

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.EndedProposal
import com.finaxis.platform.member.application.MemberAuditCommands
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.EmployerProposal
import com.finaxis.platform.member.domain.EmployerStatus
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberPermissions
import org.springframework.stereotype.Component
import java.time.Instant

/**
 * What ends a proposal on an employer (#540): an approval or rejection, by a second person unless
 * the tenant's switch is off, or the proposer's own withdrawal. They run in the transaction of
 * [EmployerService].
 */
@Component
class EmployerDecisions(
    private val guard: MemberPermissionGuard,
    private val store: EmployerStore,
    private val checks: EmployerChecks,
    private val auditService: AuditService,
    private val changes: EmployerChangeRecorder,
    private val secondPerson: EmployerSecondPerson,
) {
    /** Applies what waits: the registration, the new name and code, or the new status. */
    fun approve(target: EmployerTarget): Employer {
        val (current, proposal, selfApproved) =
            pending(target, MemberAuditActions.EMPLOYER_APPROVE)
        val applied =
            when (proposal) {
                EmployerProposal.REGISTRATION -> {
                    current.copy(status = EmployerStatus.ACTIVE)
                }

                EmployerProposal.CHANGE -> {
                    current.copy(
                        name = checkNotNull(current.proposedName),
                        checkOffCode = current.proposedCheckOffCode,
                    )
                }

                EmployerProposal.DEACTIVATION, EmployerProposal.REACTIVATION -> {
                    current.copy(status = checkNotNull(current.proposedStatus))
                }
            }
        return decide(
            target.actor,
            current,
            applied,
            Decision(MemberAuditActions.EMPLOYER_APPROVE, null, target.actor, selfApproved),
        )
    }

    /** Refuses a registration, or drops the proposed change; the reason is kept on the row. */
    fun reject(
        target: EmployerTarget,
        reason: String?,
    ): Employer {
        guard.requireTenantPermission(
            target.actor.actorId,
            target.actor.organisationId,
            MemberPermissions.EMPLOYER_APPROVE,
        )
        val stated = checks.reason(reason)
        val (current, proposal, selfApproved) =
            pending(target, MemberAuditActions.EMPLOYER_REJECT)
        val refused =
            if (proposal == EmployerProposal.REGISTRATION) {
                current.copy(status = EmployerStatus.REJECTED)
            } else {
                current
            }
        return decide(
            target.actor,
            current,
            refused,
            Decision(MemberAuditActions.EMPLOYER_REJECT, stated, null, selfApproved),
        )
    }

    /** Takes back what waits, by its proposer only: the employer is as it was before it. */
    fun withdraw(target: EmployerTarget): Employer {
        val actor = target.actor
        guard.requireTenantPermission(
            actor.actorId,
            actor.organisationId,
            MemberPermissions.EMPLOYER_MANAGE,
        )
        val (current, proposal) = waiting(target)
        if (current.proposedBy != actor.actorId) {
            refuse(
                MemberAuditActions.EMPLOYER_WITHDRAW,
                actor,
                current,
                EmployerErrors.NOT_PROPOSER,
                "Only the proposer may withdraw this.",
            )
        }
        val withdrawn =
            if (proposal == EmployerProposal.REGISTRATION) {
                current.copy(status = EmployerStatus.WITHDRAWN)
            } else {
                current
            }
        return decide(
            actor,
            current,
            withdrawn.copy(proposalWithdrawn = true),
            Decision(MemberAuditActions.EMPLOYER_WITHDRAW, reason = null, approver = null),
        )
    }

    private data class Decision(
        val action: String,
        val reason: String?,
        val approver: MemberActor?,
        val selfApproved: Boolean = false,
    )

    private fun pending(
        target: EmployerTarget,
        action: String,
    ): Triple<Employer, EmployerProposal, Boolean> {
        val actor = target.actor
        guard.requireTenantPermission(
            actor.actorId,
            actor.organisationId,
            MemberPermissions.EMPLOYER_APPROVE,
        )
        val (employer, proposal) = waiting(target)
        val selfDecision = employer.proposedBy == actor.actorId
        if (selfDecision && secondPerson.requiredBy(actor.organisationId)) {
            refuse(
                action,
                actor,
                employer,
                EmployerErrors.SELF_DECISION,
                "The proposer may not decide this employer.",
            )
        }
        return Triple(employer, proposal, selfDecision)
    }

    private fun waiting(target: EmployerTarget): Pair<Employer, EmployerProposal> {
        val employer = checks.lock(target)
        val proposal =
            employer.pending
                ?: throw ConflictException(
                    code = EmployerErrors.NOT_PENDING,
                    safeDetail = "Nothing of this employer awaits a decision.",
                )
        return employer to proposal
    }

    private fun refuse(
        action: String,
        actor: MemberActor,
        employer: Employer,
        code: String,
        detail: String,
    ): Nothing {
        auditService.recordIndependently(
            MemberAuditCommands.employer(action, actor.actorId, employer, code),
        )
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }

    private fun decide(
        actor: MemberActor,
        current: Employer,
        next: Employer,
        decision: Decision,
    ): Employer {
        val after =
            store.update(
                next.copy(
                    proposedName = null,
                    proposedCheckOffCode = null,
                    proposedStatus = null,
                    decidedBy = actor.actorId,
                    decidedAt = Instant.now(),
                    decisionReason = decision.reason,
                ),
                actor.actorId,
            )
        auditService.record(
            MemberAuditCommands.employer(
                decision.action,
                actor.actorId,
                after,
                ended = EndedProposal(current.pending, decision.selfApproved),
            ),
        )
        changes.changed(actor.actorId, current, after, decision.approver?.actorId)
        return after
    }
}
