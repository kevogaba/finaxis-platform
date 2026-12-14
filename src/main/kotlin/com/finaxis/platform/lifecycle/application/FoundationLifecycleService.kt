package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.toAuditFailureReason
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.transitions.TransitionActor
import com.finaxis.platform.common.transitions.TransitionCommand
import com.finaxis.platform.common.transitions.TransitionException
import com.finaxis.platform.common.transitions.TransitionExecution
import com.finaxis.platform.common.transitions.TransitionExecutor
import com.finaxis.platform.common.transitions.TransitionGuardException
import com.finaxis.platform.common.transitions.TransitionNotAllowedException
import com.finaxis.platform.common.transitions.TransitionResult
import com.finaxis.platform.lifecycle.domain.BranchLifecycleState
import com.finaxis.platform.lifecycle.domain.BranchLifecycleTransition
import com.finaxis.platform.lifecycle.domain.FoundationLifecycleDefinitions
import com.finaxis.platform.lifecycle.domain.LifecycleAggregate
import com.finaxis.platform.lifecycle.domain.LifecyclePrerequisites
import com.finaxis.platform.lifecycle.domain.MembershipLifecycleState
import com.finaxis.platform.lifecycle.domain.MembershipLifecycleTransition
import com.finaxis.platform.lifecycle.domain.OrganisationLifecycleState
import com.finaxis.platform.lifecycle.domain.OrganisationLifecycleTransition
import com.finaxis.platform.lifecycle.domain.UserLifecycleState
import com.finaxis.platform.lifecycle.domain.UserLifecycleTransition
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Transactional lifecycle application service. All state changes use the shared TransitionExecutor;
 * the service is the only path that persists lifecycle status, logs, and audit records.
 */
@Service
class FoundationLifecycleService(
    private val transitionExecutor: TransitionExecutor,
    private val reader: FoundationLifecycleReader,
    private val writer: FoundationLifecycleWriter,
    private val prerequisites: LifecyclePrerequisites,
    private val auditService: AuditService,
) {
    /** Applies an explicit transition to an organisation lifecycle aggregate. */
    @Transactional
    fun transition(command: OrganisationTransitionCommand): OrganisationTransitionResult {
        val aggregate =
            reader.findOrganisation(command.organisationId)
                ?: throw ResourceNotFoundException(safeDetail = "Organisation was not found.")
        aggregate.transitionReason = command.command.reason
        return executeTransition(
            TransitionExecution(
                aggregate = aggregate,
                transition = command.transition,
                graph = FoundationLifecycleDefinitions.organisationGraph(),
                command = contextualise(command.command, command.organisationId, null),
                persist = writer::saveOrganisation,
                actor = actor(),
            ),
            organisationId = command.organisationId,
            subjectUserId = null,
        )
    }

    /** Applies an explicit transition to a branch scoped to an organisation. */
    @Transactional
    fun transition(command: BranchTransitionCommand): BranchTransitionResult {
        val aggregate =
            reader.findBranch(command.organisationId, command.branchId)
                ?: throw ResourceNotFoundException(
                    safeDetail = "Branch was not found in the selected organisation.",
                )
        aggregate.transitionReason = command.command.reason
        return executeTransition(
            TransitionExecution(
                aggregate = aggregate,
                transition = command.transition,
                graph =
                    FoundationLifecycleDefinitions.branchGraph(
                        prerequisites,
                        command.organisationId,
                        command.branchId,
                    ),
                command = contextualise(command.command, command.organisationId, command.branchId),
                persist = writer::saveBranch,
                actor = actor(),
            ),
            organisationId = command.organisationId,
            subjectUserId = null,
        )
    }

    /** Applies an explicit transition to a global user in an organisation workflow. */
    @Transactional
    fun transition(command: UserTransitionCommand): UserTransitionResult {
        val aggregate =
            reader.findUser(command.userId)
                ?: throw ResourceNotFoundException(safeDetail = "User account was not found.")
        aggregate.transitionReason = command.command.reason
        return executeTransition(
            TransitionExecution(
                aggregate = aggregate,
                transition = command.transition,
                graph = FoundationLifecycleDefinitions.userGraph(prerequisites, command.userId),
                command = contextualise(command.command, command.organisationId, command.branchId),
                persist = writer::saveUser,
                actor = actor(),
            ),
            organisationId = command.organisationId,
            // A USER_ACCOUNT aggregate's id is the user (#186): the account is the subject.
            subjectUserId = command.userId,
        )
    }

    /** Applies an explicit transition to an organisation membership. */
    @Transactional
    fun transition(command: MembershipTransitionCommand): MembershipTransitionResult {
        val aggregate =
            reader.findMembership(command.organisationId, command.membershipId)
                ?: throw ResourceNotFoundException(
                    safeDetail = "Membership was not found in the selected organisation.",
                )
        aggregate.transitionReason = command.command.reason
        val userId = aggregateUserId(command.organisationId, command.membershipId)
        return executeTransition(
            TransitionExecution(
                aggregate = aggregate,
                transition = command.transition,
                graph =
                    FoundationLifecycleDefinitions.membershipGraph(
                        prerequisites,
                        command.organisationId,
                        userId,
                    ),
                command =
                    contextualise(
                        command.command,
                        command.organisationId,
                        command.branchId,
                        userId,
                    ),
                persist = writer::saveMembership,
                actor = actor(),
            ),
            organisationId = command.organisationId,
            // The member is the subject of the membership's row, though it is keyed by membership.
            subjectUserId = userId,
        )
    }

    private fun aggregateUserId(
        organisationId: UUID,
        membershipId: UUID,
    ): UUID =
        reader.membershipUserId(organisationId, membershipId)
            ?: throw ResourceNotFoundException(
                safeDetail = "Membership was not found in the selected organisation.",
            )

    /**
     * Executes a transition and always leaves an audit trail: a success record when the
     * transition commits, or a rejected/failed record when a guard, policy, or FSM check throws.
     */
    private fun <S : Enum<S>, T : Enum<T>> executeTransition(
        execution: TransitionExecution<S, T, LifecycleAggregate<S>>,
        organisationId: UUID,
        subjectUserId: UUID?,
    ): TransitionResult<S, T, LifecycleAggregate<S>> {
        val fromState = execution.aggregate.state.name
        val result =
            try {
                transitionExecutor.execute(execution)
            } catch (ex: TransitionException) {
                recordTransitionFailure(
                    execution,
                    FailedTransition(fromState, organisationId, subjectUserId),
                    ex,
                )
                throw mapTransitionFailure(ex)
            }
        recordOutcome(result, organisationId, subjectUserId)
        return result
    }

    /**
     * Maps an internal FSM failure to the exception that should reach the caller.
     *
     * [TransitionNotAllowedException] (wrong source state) and [TransitionGuardException] (a
     * guard rejected an otherwise legal transition) are both foreseeable client-facing conflicts,
     * not server faults - mapped to [ConflictException], the same safe `ApplicationException`
     * subtype every other lifecycle state-conflict already uses, instead of leaking the internal
     * FSM exception type to `ApiExceptionHandler`'s generic 500 fallback. Every current guard
     * message (`domain/FoundationLifecycleDefinitions.kt`) is deliberately written as safe,
     * actionable, business-level text with no internal identifiers, so it is passed through as the
     * conflict's safe detail; `TransitionNotAllowedException`'s message names internal FSM
     * states/transitions, so it is not. [InvalidTransitionException] is deliberately left
     * unmapped: it can only occur from a transition-graph misconfiguration (an enum member with no
     * matching `TransitionDefinition`), never from any input a client controls, so it should
     * surface loudly as a 500 rather than be disguised as a safe 409. The original exception is
     * always preserved as `cause` so it is never silently discarded.
     */
    private fun mapTransitionFailure(ex: TransitionException): RuntimeException =
        when (ex) {
            is TransitionNotAllowedException -> {
                ConflictException(cause = ex)
            }

            is TransitionGuardException -> {
                ConflictException(
                    safeDetail =
                        ex.message
                            ?: "The request conflicts with the current resource state.",
                    cause = ex,
                )
            }

            else -> {
                ex
            }
        }

    private fun <S : Enum<S>, T : Enum<T>> recordTransitionFailure(
        execution: TransitionExecution<S, T, LifecycleAggregate<S>>,
        failed: FailedTransition,
        ex: TransitionException,
    ) {
        val aggregate = execution.aggregate
        val (fromState, organisationId, subjectUserId) = failed
        // Recorded in a new transaction (recordIndependently) because this method's caller
        // rethrows ex, which rolls back the enclosing @Transactional transition(...) call - without
        // that isolation this audit row would be rolled back along with it.
        auditService.recordIndependently(
            auditService.lifecycleTransitionCommand(
                actorId = RequestContexts.actor()?.userId ?: SystemActor.ID,
                tenantId = organisationId,
                aggregateType = aggregate.aggregateType,
                aggregateId = aggregate.aggregateId,
                transition = execution.transition.name,
                fromState = fromState,
                toState = TRANSITION_NOT_REACHED,
                branchId = aggregateBranchId(aggregate.aggregateType, aggregate.aggregateId),
                subjectUserId = subjectUserId,
                outcome =
                    if (ex is TransitionGuardException) {
                        AuditOutcome.DENIED
                    } else {
                        AuditOutcome.FAILURE
                    },
                reason = ex.toAuditFailureReason(),
                requestId = execution.command.requestId,
            ),
        )
    }

    private fun <S : Enum<S>, T : Enum<T>> recordOutcome(
        result: TransitionResult<S, T, LifecycleAggregate<S>>,
        organisationId: UUID,
        subjectUserId: UUID?,
    ) {
        auditService.recordLifecycleTransition(
            actorId = RequestContexts.actor()?.userId ?: SystemActor.ID,
            tenantId = organisationId,
            aggregateType = result.aggregate.aggregateType,
            aggregateId = result.aggregate.aggregateId,
            transition = result.transition.name,
            fromState = result.fromState.name,
            toState = result.toState.name,
            outcome = AuditOutcome.SUCCESS,
            branchId =
                aggregateBranchId(result.aggregate.aggregateType, result.aggregate.aggregateId),
            subjectUserId = subjectUserId,
            reason = result.log.reason,
            requestId = result.log.requestId,
        )
    }

    /**
     * The branch an FSM row is about: the aggregate itself when it is a branch, and none for any
     * other aggregate. It comes from the aggregate, never from the caller's selected branch (#186).
     */
    private fun aggregateBranchId(
        aggregateType: String,
        aggregateId: String,
    ): UUID? = if (aggregateType == BRANCH_AUDIT_ENTITY_TYPE) UUID.fromString(aggregateId) else null

    private fun contextualise(
        command: TransitionCommand,
        organisationId: UUID,
        branchId: UUID?,
        userId: UUID? = null,
    ): TransitionCommand =
        command.copy(
            metadata =
                command.metadata +
                    mapOf(
                        ORGANISATION_ID to organisationId.toString(),
                        BRANCH_ID to branchId?.toString(),
                    ) +
                    userId?.let { mapOf(USER_ID to it.toString()) }.orEmpty(),
        )

    private fun actor(): TransitionActor =
        RequestContexts.actor()?.let { actor ->
            if (SystemActor.isSystemActor(actor.userId)) {
                TransitionActor(SYSTEM, actor.userId.toString(), SYSTEM)
            } else {
                TransitionActor(USER, actor.userId.toString(), actor.username)
            }
        } ?: TransitionActor(SYSTEM, SystemActor.ID.toString(), SYSTEM)

    private companion object {
        const val ORGANISATION_ID = "organisationId"
        const val BRANCH_ID = "branchId"
        const val USER_ID = "userId"
        const val TRANSITION_NOT_REACHED = "N/A"
        const val USER = "USER"
        const val SYSTEM = "SYSTEM"
    }
}

typealias OrganisationTransitionResult =
    TransitionResult<
        OrganisationLifecycleState,
        OrganisationLifecycleTransition,
        LifecycleAggregate<OrganisationLifecycleState>,
    >

typealias BranchTransitionResult =
    TransitionResult<
        BranchLifecycleState,
        BranchLifecycleTransition,
        LifecycleAggregate<BranchLifecycleState>,
    >

typealias UserTransitionResult =
    TransitionResult<
        UserLifecycleState,
        UserLifecycleTransition,
        LifecycleAggregate<UserLifecycleState>,
    >

typealias MembershipTransitionResult =
    TransitionResult<
        MembershipLifecycleState,
        MembershipLifecycleTransition,
        LifecycleAggregate<MembershipLifecycleState>,
    >

/** What the audit row of a rejected transition needs besides the execution itself. */
private data class FailedTransition(
    val fromState: String,
    val organisationId: UUID,
    val subjectUserId: UUID?,
)
