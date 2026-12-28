package com.finaxis.platform.member.application.employer

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.MemberAuditCommands
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.EmployerStatus
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberPermissions
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** What a registration states. */
data class RegisterEmployerCommand(
    val actor: MemberActor,
    val code: String,
    val name: String,
    val checkOffCode: String?,
)

/** A new name and check-off code for an approved employer. */
data class ChangeEmployerCommand(
    val actor: MemberActor,
    val employerId: UUID,
    val rowVersion: Long,
    val name: String,
    val checkOffCode: String?,
)

/** The employer a proposal or a decision acts on, as the caller read it. */
data class EmployerTarget(
    val actor: MemberActor,
    val employerId: UUID,
    val rowVersion: Long,
)

/**
 * The tenant's employer register (ADR 0062 P15; #540): one person registers an employer or
 * proposes a change, deactivation or reactivation, and another approves or rejects it (or the
 * same person while the tenant's switch is off), unless the proposer withdraws it first (see
 * [EmployerDecisions]). One proposal waits at a time. Reads need `employer.view`, tenant-wide or
 * at any branch, since an employer carries no branch.
 */
@Service
class EmployerService(
    private val guard: MemberPermissionGuard,
    private val store: EmployerStore,
    private val decisions: EmployerDecisions,
    private val checks: EmployerChecks,
    private val auditService: AuditService,
    private val changes: EmployerChangeRecorder,
) {
    /** Registers an employer, which waits as `PENDING_APPROVAL`. */
    @Transactional
    fun register(command: RegisterEmployerCommand): Employer {
        val actor = command.actor
        requireManage(actor)
        val employer =
            NewEmployer(
                organisationId = actor.organisationId,
                code = checks.code(command.code),
                name = checks.name(command.name),
                checkOffCode = checks.checkOffCode(command.checkOffCode),
                proposedBy = actor.actorId,
            )
        val inserted =
            try {
                store.insert(employer)
            } catch (ex: DuplicateKeyException) {
                throw ConflictException(
                    code = EmployerErrors.CODE_TAKEN,
                    safeDetail = "Another employer holds this code.",
                    cause = ex,
                )
            }
        record(MemberAuditActions.EMPLOYER_CREATE, actor, inserted)
        changes.registered(actor.actorId, inserted)
        return inserted
    }

    /** Proposes a new name and check-off code. */
    @Transactional
    fun change(command: ChangeEmployerCommand): Employer {
        val target = EmployerTarget(command.actor, command.employerId, command.rowVersion)
        return propose(target, MemberAuditActions.EMPLOYER_CHANGE) { current ->
            checks.requireStatus(current, EmployerStatus.ACTIVE, EmployerStatus.INACTIVE)
            val name = checks.name(command.name)
            val checkOffCode = checks.checkOffCode(command.checkOffCode)
            if (name == current.name && checkOffCode == current.checkOffCode) {
                throw InvalidOperationException(
                    code = EmployerErrors.UNCHANGED,
                    safeDetail = "The change states the approved name and check-off code.",
                )
            }
            current.copy(proposedName = name, proposedCheckOffCode = checkOffCode)
        }
    }

    /** Proposes to deactivate an `ACTIVE` employer. */
    @Transactional
    fun deactivate(target: EmployerTarget): Employer =
        propose(target, MemberAuditActions.EMPLOYER_DEACTIVATE) {
            checks.requireStatus(it, EmployerStatus.ACTIVE)
            it.copy(proposedStatus = EmployerStatus.INACTIVE)
        }

    /** Proposes to reactivate an `INACTIVE` employer. */
    @Transactional
    fun reactivate(target: EmployerTarget): Employer =
        propose(target, MemberAuditActions.EMPLOYER_REACTIVATE) {
            checks.requireStatus(it, EmployerStatus.INACTIVE)
            it.copy(proposedStatus = EmployerStatus.ACTIVE)
        }

    /** Approves what another person proposed. */
    @Transactional
    fun approve(target: EmployerTarget): Employer = decisions.approve(target)

    /** Rejects what another person proposed, with a reason. */
    @Transactional
    fun reject(
        target: EmployerTarget,
        reason: String?,
    ): Employer = decisions.reject(target, reason)

    /** Takes back what the caller proposed. */
    @Transactional
    fun withdraw(target: EmployerTarget): Employer = decisions.withdraw(target)

    /** A page of the tenant's employers, by code. */
    @GatedRead
    @Transactional(readOnly = true)
    fun search(
        actor: MemberActor,
        filter: EmployerFilter,
    ): EmployerPage {
        requireView(actor)
        requireValidPage(filter.page, filter.size)
        return store.search(actor.organisationId, filter.copy(q = checks.query(filter.q)))
    }

    /**
     * The `ACTIVE` employers an officer may name in an application, by code, under
     * `member.capture` at any branch: they need not hold `employer.view` to record who a member
     * works for, and see no proposal.
     */
    @GatedRead
    @Transactional(readOnly = true)
    fun captureOptions(
        actor: MemberActor,
        q: String?,
        page: Int,
        size: Int,
    ): EmployerPage {
        val visibility =
            guard.mutationBranchVisibility(
                actor.actorId,
                actor.organisationId,
                MemberPermissions.CAPTURE,
            )
        if (visibility.isNone) throw MissingPermissionException(MemberPermissions.CAPTURE)
        requireValidPage(page, size)
        return store.search(
            actor.organisationId,
            EmployerFilter(EmployerStatus.ACTIVE, null, checks.query(q), page, size),
        )
    }

    /** One employer; another tenant's is not found. */
    @GatedRead
    @Transactional(readOnly = true)
    fun get(
        actor: MemberActor,
        employerId: UUID,
    ): Employer {
        requireView(actor)
        return store.find(actor.organisationId, employerId) ?: throw ResourceNotFoundException()
    }

    private fun propose(
        target: EmployerTarget,
        action: String,
        next: (Employer) -> Employer,
    ): Employer {
        val actor = target.actor
        requireManage(actor)
        val current = checks.lock(target)
        checks.requireNothingPending(current)
        val after =
            store.update(
                next(current).copy(
                    proposedBy = actor.actorId,
                    decidedBy = null,
                    decidedAt = null,
                    decisionReason = null,
                    proposalWithdrawn = false,
                ),
                actor.actorId,
            )
        record(action, actor, after)
        changes.changed(actor.actorId, current, after)
        return after
    }

    private fun record(
        action: String,
        actor: MemberActor,
        employer: Employer,
    ) {
        auditService.record(MemberAuditCommands.employer(action, actor.actorId, employer))
    }

    private fun requireManage(actor: MemberActor) {
        guard.requireTenantPermission(
            actor.actorId,
            actor.organisationId,
            MemberPermissions.EMPLOYER_MANAGE,
        )
    }

    // An employer carries no branch, so the view held at any branch shows the whole register.
    private fun requireView(actor: MemberActor) {
        val visibility =
            guard.branchVisibility(
                actor.actorId,
                actor.organisationId,
                MemberPermissions.EMPLOYER_VIEW,
            )
        if (visibility.isNone) {
            throw MissingPermissionException(MemberPermissions.EMPLOYER_VIEW)
        }
    }
}
