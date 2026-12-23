package com.finaxis.platform.iam.application.role

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.transitions.ExternalizedTransitionEvent
import com.finaxis.platform.common.transitions.TransitionActor
import com.finaxis.platform.common.transitions.TransitionCommand
import com.finaxis.platform.common.transitions.TransitionEventPublisher
import com.finaxis.platform.common.transitions.TransitionException
import com.finaxis.platform.common.transitions.TransitionExecution
import com.finaxis.platform.common.transitions.TransitionExecutor
import com.finaxis.platform.common.transitions.TransitionGuardException
import com.finaxis.platform.common.transitions.TransitionNotAllowedException
import com.finaxis.platform.iam.application.authorization.PermissionCacheInvalidator
import com.finaxis.platform.iam.application.port.outbound.IamAdministrationPersistence
import com.finaxis.platform.iam.application.port.outbound.RoleAssignmentTarget
import com.finaxis.platform.iam.application.port.outbound.RoleSnapshot
import com.finaxis.platform.iam.domain.MembershipStatus
import com.finaxis.platform.iam.domain.OrganisationStatus
import com.finaxis.platform.iam.domain.RoleAggregate
import com.finaxis.platform.iam.domain.RoleLifecycle
import com.finaxis.platform.iam.domain.RoleStatus
import com.finaxis.platform.iam.domain.RoleTransition
import com.finaxis.platform.lifecycle.BranchVisibility
import com.finaxis.platform.lifecycle.PermissionGuard
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

/** Coordinates organisation-scoped role, permission, and user-role assignment administration. */
@Service
// One cohesive role-administration service; constructor injection of collaborators.
@Suppress("TooManyFunctions", "LongParameterList")
class RoleManagementService(
    private val persistence: IamAdministrationPersistence,
    private val auditService: AuditService,
    private val eventPublisher: TransitionEventPublisher,
    private val permissionCacheInvalidator: PermissionCacheInvalidator,
    private val permissionGuard: PermissionGuard,
    private val compositionGuard: RoleCompositionGuard,
    private val transitionExecutor: TransitionExecutor,
) {
    private val roleGraph = RoleLifecycle.graph(persistence::countActiveAssignmentsForRole)

    /** Creates an active tenant-managed role after validating its unique code and name. */
    @Transactional
    fun createTenantRole(command: CreateTenantRole): RoleResult {
        requireTenantPermission(command.actorId, command.organisationId, "role.create")
        invalidOperationUnless(command.roleCode.isNotBlank())
        invalidOperationUnless(command.roleName.isNotBlank())
        // An archived role keeps its code, so the code can be taken by a role nobody lists.
        conflictUnless(
            !persistence.roleCodeExists(command.organisationId, command.roleCode),
            "A role with this code already exists in the organisation. An archived role keeps " +
                "its code reserved.",
        )
        val roleId =
            persistence.createRole(
                command.organisationId,
                command.roleCode,
                command.roleName,
                command.description,
                command.actorId,
            )
        audit(
            RoleActor(command.organisationId, command.actorId, command.requestId),
            roleId,
            "role.create",
        )
        return RoleResult(roleId, RoleStatus.ACTIVE)
    }

    /** Updates mutable descriptive attributes of a tenant-managed role. */
    @Transactional
    fun updateTenantRole(command: UpdateTenantRole): RoleResult {
        requireTenantPermission(command.actorId, command.organisationId, "role.update")
        // The web layer refuses a blank value first (400); this holds for every other caller, as
        // createTenantRole's check does (#340).
        invalidOperationUnless(command.roleName?.isNotBlank() ?: true)
        invalidOperationUnless(command.description?.isNotBlank() ?: true)
        val role = requiredRole(command.organisationId, command.roleId)
        requireEditable(role)
        persistence.updateRole(
            command.organisationId,
            command.roleId,
            command.roleName,
            command.changesDescription,
            command.description,
            role.rowVersion,
            command.actorId,
        )
        audit(
            RoleActor(command.organisationId, command.actorId, command.requestId),
            command.roleId,
            "role.update",
        )
        return RoleResult(command.roleId, role.status)
    }

    /** Re-enables a disabled tenant-managed role that is visible in the selected organisation. */
    @Transactional
    fun activateRole(command: ActivateRole): RoleResult =
        transition(
            RoleTarget(command.organisationId, command.roleId, command.actorId, command.requestId),
            "role.activate",
        ) { RoleTransition.ACTIVATE }

    /** Disables an active tenant-managed role that is visible in the selected organisation. */
    @Transactional
    fun deactivateRole(command: DeactivateRole): RoleResult =
        transition(
            RoleTarget(command.organisationId, command.roleId, command.actorId, command.requestId),
            "role.deactivate",
        ) { RoleTransition.DEACTIVATE }

    /**
     * Archives an `ACTIVE` or `DISABLED` tenant-managed role: a terminal state with no way back.
     * Refused with a 409 naming the count while the role has an ACTIVE assignment, for a system
     * role, and for a role that is already archived. The role's row lock is taken before the
     * assignments are counted, and `assignRoleToUser` and the invitation take the same lock, so a
     * concurrent assignment either commits first (and is counted) or waits and is refused
     * (ADR 0035). The FSM row is the audit record; the code stays reserved.
     */
    @Transactional
    fun archiveRole(command: ArchiveRole): RoleResult =
        transition(
            RoleTarget(command.organisationId, command.roleId, command.actorId, command.requestId),
            "role.archive",
        ) { status ->
            if (status == RoleStatus.DISABLED) {
                RoleTransition.ARCHIVE_DISABLED
            } else {
                RoleTransition.ARCHIVE
            }
        }

    /** Idempotently grants a catalogue permission and evicts affected permission caches. */
    @Transactional
    fun assignPermissionToRole(command: AssignPermissionToRole) {
        requireTenantPermission(command.actorId, command.organisationId, "role.assign_permission")
        val role = persistence.lockRole(command.organisationId, command.roleId).orResourceNotFound()
        requireEditable(role)
        // Only the seeded administrator roles hold it, granted by migration (#342, ADR 0044):
        // composing it into any role would let its holders assign themselves anything.
        if (command.permissionCode == SELF_ASSIGN) {
            throw InvalidOperationException(safeDetail = SELF_ASSIGN_NOT_GRANTABLE)
        }
        val holders = persistence.membershipIdsWithRole(command.organisationId, command.roleId)
        requireMayWidenHeldRole(command.actorId, command.organisationId, holders)
        val permissionId =
            persistence
                .permissionIdByCode(
                    command.permissionCode,
                ).orResourceNotFound()
        compositionGuard.requireViewsHeld(
            command.organisationId,
            command.roleId,
            command.permissionCode,
        )
        persistence.grantPermission(
            command.organisationId,
            command.roleId,
            permissionId,
            command.actorId,
        )
        // The holders read above: the role lock keeps the set unchanged until commit.
        holders.forEach(permissionCacheInvalidator::evictMembershipAfterCompletion)
        audit(
            RoleActor(command.organisationId, command.actorId, command.requestId),
            command.roleId,
            "role.assign_permission",
            AuditExtras(
                metadata =
                    mapOf(
                        "permissionCode" to command.permissionCode,
                        "riskLevel" to
                            (persistence.permissionRiskLevel(command.permissionCode) ?: "UNKNOWN"),
                    ),
            ),
        )
    }

    /**
     * Removes a permission grant from a mutable role and evicts affected permission caches. The
     * caller is authorised first (the mutation and its views), and only then is the grant read to
     * learn its permission code, so a refused caller learns nothing about the grant.
     */
    @Transactional
    fun removePermissionFromRole(command: RemovePermissionFromRole) {
        requireTenantPermission(command.actorId, command.organisationId, "role.remove_permission")
        val role = persistence.lockRole(command.organisationId, command.roleId).orResourceNotFound()
        val permissionCode =
            persistence
                .grantedPermissionCode(
                    command.organisationId,
                    command.roleId,
                    command.rolePermissionId,
                ).orResourceNotFound(safeDetail = "Role permission not found")
        requireEditable(role)
        val permissionId = persistence.permissionIdByCode(permissionCode).orResourceNotFound()
        compositionGuard.requireNoDependants(
            command.organisationId,
            command.roleId,
            permissionCode,
        )
        persistence.removePermission(
            command.organisationId,
            command.roleId,
            permissionId,
            command.actorId,
        )
        invalidateRoleMemberships(command.organisationId, command.roleId)
        audit(
            RoleActor(command.organisationId, command.actorId, command.requestId),
            command.roleId,
            "role.remove_permission",
            AuditExtras(metadata = mapOf("permissionCode" to permissionCode)),
        )
    }

    /** Assigns a role idempotently after validating organisation membership and scope. */
    @Transactional
    fun assignRoleToUser(command: AssignRoleToUser): RoleAssignmentResult {
        // Authorise before any lookup, so a caller without the grant learns nothing about which
        // membership, role or branch ids exist.
        requireRoleAssignmentPermission(
            command.actorId,
            command.organisationId,
            command.scopeType,
            command.branchId,
            "user.assign_role",
        )
        requireSelfAssignmentAllowed(command.actorId, command.organisationId, command.userId)
        val membership =
            persistence
                .membership(
                    command.organisationId,
                    command.userId,
                ).orResourceNotFound()
        conflictUnless(membership.status != MembershipStatus.REVOKED)
        conflictUnless(
            persistence.organisationStatus(command.organisationId) == OrganisationStatus.ACTIVE,
        )
        // Locked before the status is read, and held until commit, so an archive of this role
        // either committed first (the status below is ARCHIVED and the assignment is refused) or
        // waits for this one and counts it. The foreign key alone does not serialise the two:
        // its FOR KEY SHARE does not conflict with the archive's FOR NO KEY UPDATE (ADR 0035).
        val role = persistence.lockRole(command.organisationId, command.roleId).orResourceNotFound()
        validateScope(command)
        persistence
            .activeRoleAssignment(
                command.organisationId,
                command.userId,
                command.roleId,
                command.scopeType,
                command.branchId,
            )?.let { return RoleAssignmentResult(it, ACTIVE) }
        // Only a new assignment needs an ACTIVE role, so a repeat of one that exists stays
        // idempotent. A DISABLED or ARCHIVED role grants nothing but would start to once it is
        // re-enabled; the invitation path already refuses it the same way.
        invalidOperationUnless(role.status == RoleStatus.ACTIVE)
        val assignmentId =
            persistence.assignRole(
                command.organisationId,
                command.userId,
                command.roleId,
                command.scopeType,
                command.branchId,
                command.actorId,
            )
        permissionCacheInvalidator.evictMembershipAfterCompletion(membership.id)
        auditAssignment(command, assignmentId)
        publishAssignment(command, ASSIGN, INACTIVE, ACTIVE, ROLE_ASSIGNED_TARGET)
        return RoleAssignmentResult(assignmentId, ACTIVE)
    }

    private fun auditAssignment(
        command: AssignRoleToUser,
        assignmentId: UUID,
    ) = audit(
        RoleActor(command.organisationId, command.actorId, command.requestId),
        assignmentId,
        "user.assign_role",
        AuditExtras(
            metadata =
                assignmentMetadata(
                    command.organisationId,
                    command.roleId,
                    command.scopeType,
                    command.branchId,
                ),
            resourceType = "USER_ROLE_ASSIGNMENT",
            branchId = assignmentBranchId(command.scopeType, command.branchId),
            // The assignee is the subject, not the administrator who assigned the role (#186).
            subjectUserId = command.userId,
        ),
    )

    /** Revokes an active role assignment, preserving an idempotent no-op for absent assignments. */
    @Transactional
    fun revokeRoleFromUser(command: RevokeRoleFromUser) {
        requireRoleAssignmentPermission(
            command.actorId,
            command.organisationId,
            command.scopeType,
            command.branchId,
            REVOKE_ROLE,
        )
        val assignmentId =
            persistence.activeRoleAssignment(
                command.organisationId,
                command.userId,
                command.roleId,
                command.scopeType,
                command.branchId,
            ) ?: return
        if (!persistence.revokeRole(
                command.organisationId,
                command.userId,
                command.roleId,
                command.scopeType,
                command.branchId,
                command.actorId,
            )
        ) {
            return
        }
        persistence.membership(command.organisationId, command.userId)?.let {
            permissionCacheInvalidator.evictMembershipAfterCompletion(it.id)
        }
        audit(
            RoleActor(command.organisationId, command.actorId, command.requestId),
            assignmentId,
            "user.revoke_role",
            AuditExtras(
                metadata =
                    assignmentMetadata(
                        command.organisationId,
                        command.roleId,
                        command.scopeType,
                        command.branchId,
                    ),
                resourceType = "USER_ROLE_ASSIGNMENT",
                branchId = assignmentBranchId(command.scopeType, command.branchId),
                subjectUserId = command.userId,
            ),
        )
        publishRevocation(command)
    }

    /**
     * Revokes the role assignment [RevokeRoleAssignment.assignmentId] through an **authorised
     * combined lookup** (ADR 0030, decision 6): the permission check depends on the assignment's
     * scope, which only the row knows, so the row is read here, never returned, and the caller
     * is refused before and after the read alike.
     *
     * First the caller's visibility for `user.revoke_role` and its view is resolved from grants
     * alone (403, naming the code held nowhere). A caller whose grants are tenant-wide gets 404
     * for an unknown id. Any other caller gets the **same** 403 `Missing permission:
     * user.revoke_role.` for an unknown id, for a `TENANT`-scope row (which needs a tenant-wide
     * grant) and for a row on a branch it may not act on, so existence is no oracle. A row it
     * may act on is revoked exactly as [revokeRoleFromUser] does, which re-checks the same scope
     * through the same per-request memo.
     */
    @Transactional
    fun revokeRoleAssignment(command: RevokeRoleAssignment) {
        val visibility =
            permissionGuard.mutationBranchVisibility(
                command.actorId,
                command.organisationId,
                REVOKE_ROLE,
            )
        val target = persistence.findRoleAssignment(command.organisationId, command.assignmentId)
        if (target == null && visibility == BranchVisibility.AllBranches) {
            throw ResourceNotFoundException(
                safeDetail = "Role assignment not found: ${command.assignmentId}",
            )
        }
        if (target == null || !mayRevoke(visibility, target)) {
            throw MissingPermissionException(REVOKE_ROLE)
        }
        revokeRoleFromUser(
            RevokeRoleFromUser(
                command.organisationId,
                target.userId,
                target.roleId,
                target.scopeType,
                target.branchId,
                command.actorId,
                command.requestId,
            ),
        )
    }

    /**
     * Runs the role transition [pick] chooses for the role's current status through the shared
     * executor: the status change, its `role_transition_log` row and its single audit row commit
     * together. Any status the graph has no edge from (a repeat, or an archived role) is a 409
     * before anything is written or audited.
     */
    private fun transition(
        target: RoleTarget,
        permissionCode: String,
        pick: (RoleStatus) -> RoleTransition,
    ): RoleResult {
        val organisationId = target.organisationId
        val roleId = target.roleId
        val actorId = target.actorId
        val requestId = target.requestId
        requireTenantPermission(actorId, organisationId, permissionCode)
        // Locked, so of two concurrent calls the second reads the state the first left and is a
        // clean 409, not a stale `row_version` write that surfaces as a 500, and so an archive
        // counts assignments no concurrent assignment can add to (ADR 0035).
        val role = persistence.lockRole(organisationId, roleId).orResourceNotFound()
        requireMutable(role)
        val transition = pick(role.status)
        // Re-enabling a DISABLED role gives its holders its permissions back (#342, ADR 0044).
        if (transition == RoleTransition.ACTIVATE && role.status == RoleStatus.DISABLED) {
            val holders = persistence.membershipIdsWithRole(organisationId, roleId)
            requireMayWidenHeldRole(actorId, organisationId, holders)
        }
        val result =
            try {
                transitionExecutor.execute(
                    TransitionExecution(
                        aggregate = RoleAggregate(roleId, organisationId, role.status),
                        transition = transition,
                        graph = roleGraph,
                        command =
                            TransitionCommand(
                                metadata = mapOf("organisationId" to organisationId.toString()),
                                requestId = requestId,
                            ),
                        actor = TransitionActor("USER", actorId.toString()),
                        persist = { aggregate ->
                            persistence.setRoleStatus(
                                organisationId,
                                roleId,
                                aggregate.state,
                                role.rowVersion,
                                actorId,
                            )
                            aggregate
                        },
                    ),
                )
            } catch (ex: TransitionException) {
                throw mapTransitionFailure(ex)
            }
        invalidateRoleMemberships(organisationId, roleId)
        auditService.recordLifecycleTransition(
            actorId = actorId,
            tenantId = organisationId,
            aggregateType = RoleAggregate.AGGREGATE_TYPE,
            aggregateId = roleId.toString(),
            // Both archive edges are one action, so every archive is one search; the from-state
            // in the row says which state it left, and the log keeps the exact edge.
            transition = auditedName(result.transition),
            fromState = result.fromState.name,
            toState = result.toState.name,
            outcome = AuditOutcome.SUCCESS,
            requestId = requestId,
        )
        return RoleResult(roleId, result.toState)
    }

    private fun auditedName(transition: RoleTransition): String =
        if (transition == RoleTransition.ARCHIVE_DISABLED) {
            RoleTransition.ARCHIVE.name
        } else {
            transition.name
        }

    /**
     * An FSM refusal is a foreseeable client-facing conflict, not a server fault. The guard's
     * message is written as safe business text (it names a count, no identifier), so it is passed
     * through; a wrong-source-state message names internal states, so it is not.
     */
    private fun mapTransitionFailure(ex: TransitionException): RuntimeException =
        when (ex) {
            is TransitionNotAllowedException -> {
                ConflictException(cause = ex)
            }

            is TransitionGuardException -> {
                ConflictException(
                    safeDetail =
                        ex.message ?: "The request conflicts with the current resource state.",
                    cause = ex,
                )
            }

            else -> {
                ex
            }
        }

    private fun requiredRole(
        organisationId: UUID,
        roleId: UUID,
    ): RoleSnapshot = persistence.findRole(organisationId, roleId).orResourceNotFound()

    private fun requireMutable(role: RoleSnapshot) {
        conflictUnless(!role.systemRole)
    }

    /** A system role is fixed, and an archived one is final: neither is edited (ADR 0035). */
    private fun requireEditable(role: RoleSnapshot) {
        requireMutable(role)
        conflictUnless(
            role.status != RoleStatus.ARCHIVED,
            "An archived role is final and cannot be changed.",
        )
    }

    private fun validateScope(command: AssignRoleToUser) {
        when (command.scopeType) {
            RoleScopeType.BRANCH -> {
                conflictUnless(
                    persistence.hasActiveBranchAssignment(
                        command.organisationId,
                        command.userId,
                        requireBranchScopeBranchId(command.branchId),
                    ),
                )
            }

            RoleScopeType.TENANT -> {
                invalidOperationUnless(command.branchId == null)
            }
        }
    }

    private fun requireRoleAssignmentPermission(
        actorId: UUID,
        organisationId: UUID,
        scopeType: RoleScopeType,
        branchId: UUID?,
        permissionCode: String,
    ) {
        when (scopeType) {
            RoleScopeType.TENANT -> {
                requireTenantPermission(actorId, organisationId, permissionCode)
            }

            RoleScopeType.BRANCH -> {
                permissionGuard.requireBranchPermission(
                    actorId,
                    organisationId,
                    requireBranchScopeBranchId(branchId),
                    permissionCode,
                )
            }
        }
    }

    /**
     * Adding a permission to, or re-enabling, a role the caller holds (an ACTIVE assignment at any
     * scope, so their membership is among the role's [holders]) adds to their own access, so it
     * also needs `user.assign_self` tenant-wide (#342, ADR 0044). [holders] is read under the role
     * lock, which every new assignment of the role also takes, so an assignment to the caller
     * cannot land between this check and the change.
     */
    private fun requireMayWidenHeldRole(
        actorId: UUID,
        organisationId: UUID,
        holders: List<UUID>,
    ) {
        val own = persistence.membership(organisationId, actorId)?.id ?: return
        if (own in holders) requireTenantPermission(actorId, organisationId, SELF_ASSIGN)
    }

    /**
     * A self-assignment also needs `user.assign_self` tenant-wide, which only the seeded
     * administrator roles hold (#342, ADR 0044). It runs before any lookup, so even a repeat of an
     * assignment that exists is refused.
     */
    private fun requireSelfAssignmentAllowed(
        actorId: UUID,
        organisationId: UUID,
        userId: UUID,
    ) {
        if (userId == actorId) requireTenantPermission(actorId, organisationId, SELF_ASSIGN)
    }

    private fun requireTenantPermission(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ) {
        permissionGuard.requireTenantPermission(actorId, organisationId, permissionCode)
    }

    private fun invalidateRoleMemberships(
        organisationId: UUID,
        roleId: UUID,
    ) {
        persistence.membershipIdsWithRole(organisationId, roleId).forEach(
            permissionCacheInvalidator::evictMembershipAfterCompletion,
        )
    }

    private fun audit(
        actor: RoleActor,
        resourceId: UUID,
        action: String,
        extras: AuditExtras = AuditExtras(),
    ) {
        val (organisationId, actorId, requestId) = actor
        val metadata = extras.metadata
        val resourceType = extras.resourceType
        val branchId = extras.branchId
        val subjectUserId = extras.subjectUserId
        auditService.record(
            AuditCommand(
                actorType = "USER",
                actorId = actorId.toString(),
                tenantId = organisationId.toString(),
                action = action,
                resourceType = resourceType,
                resourceId = resourceId.toString(),
                branchId = branchId?.toString(),
                subjectUserId = subjectUserId?.toString(),
                outcome = AuditOutcome.SUCCESS,
                requestId = requestId,
                metadata = metadata,
            ),
        )
    }

    private fun assignmentMetadata(
        organisationId: UUID,
        roleId: UUID,
        scopeType: RoleScopeType,
        branchId: UUID?,
    ): Map<String, String> =
        buildMap {
            put("organisationId", organisationId.toString())
            put("roleId", roleId.toString())
            put("scopeType", scopeType.name)
            branchId?.let { put("branchId", it.toString()) }
        }

    /**
     * The branch a role assignment is about: its branch when the scope is BRANCH, and none for a
     * tenant-scoped assignment, whatever branch the caller has selected (#186).
     */
    private fun assignmentBranchId(
        scopeType: RoleScopeType,
        branchId: UUID?,
    ): UUID? = branchId.takeIf { scopeType == RoleScopeType.BRANCH }

    /** Scopes the event aggregate id by branch so branch-scoped assignments stay distinct. */
    private fun roleAssignmentAggregateId(
        userId: UUID,
        roleId: UUID,
        scopeType: RoleScopeType,
        branchId: UUID?,
    ): String = "$userId:$roleId:$scopeType" + branchId?.let { ":$it" }.orEmpty()

    private fun publishAssignment(
        command: AssignRoleToUser,
        transition: String,
        fromState: String,
        toState: String,
        target: String,
    ) {
        eventPublisher.publish(
            ExternalizedTransitionEvent(
                target = target,
                aggregateType = "USER_ROLE_ASSIGNMENT",
                aggregateId =
                    roleAssignmentAggregateId(
                        command.userId,
                        command.roleId,
                        command.scopeType,
                        command.branchId,
                    ),
                transition = transition,
                fromState = fromState,
                toState = toState,
                actor = TransitionActor("USER", command.actorId.toString()),
                occurredAt = Instant.now(),
                metadata =
                    assignmentMetadata(
                        command.organisationId,
                        command.roleId,
                        command.scopeType,
                        command.branchId,
                    ),
            ),
        )
    }

    private fun publishRevocation(command: RevokeRoleFromUser) {
        eventPublisher.publish(
            ExternalizedTransitionEvent(
                target = ROLE_REVOKED_TARGET,
                aggregateType = "USER_ROLE_ASSIGNMENT",
                aggregateId =
                    roleAssignmentAggregateId(
                        command.userId,
                        command.roleId,
                        command.scopeType,
                        command.branchId,
                    ),
                transition = REVOKE,
                fromState = ACTIVE,
                toState = REVOKED,
                actor = TransitionActor("USER", command.actorId.toString()),
                occurredAt = Instant.now(),
                metadata =
                    assignmentMetadata(
                        command.organisationId,
                        command.roleId,
                        command.scopeType,
                        command.branchId,
                    ),
            ),
        )
    }

    private companion object {
        const val SELF_ASSIGN = "user.assign_self"
        const val SELF_ASSIGN_NOT_GRANTABLE =
            "user.assign_self is held only by the seeded administrator roles and cannot be granted."
        const val REVOKE_ROLE = "user.revoke_role"
        const val ACTIVE = "ACTIVE"
        const val INACTIVE = "INACTIVE"
        const val REVOKED = "REVOKED"
        const val ASSIGN = "ASSIGN"
        const val REVOKE = "REVOKE"
        const val ROLE_ASSIGNED_TARGET = "finaxis.iam.user.role-assigned"
        const val ROLE_REVOKED_TARGET = "finaxis.iam.user.role-revoked"
    }
}

private fun invalidOperationUnless(condition: Boolean) {
    if (!condition) throw InvalidOperationException()
}

private fun conflictUnless(
    condition: Boolean,
    safeDetail: String? = null,
) {
    if (!condition) {
        throw safeDetail?.let { ConflictException(safeDetail = it) } ?: ConflictException()
    }
}

/** A `TENANT` row needs a tenant-wide grant; a `BRANCH` row, a grant on that branch. */
private fun mayRevoke(
    visibility: BranchVisibility,
    target: RoleAssignmentTarget,
): Boolean =
    visibility == BranchVisibility.AllBranches ||
        (
            target.scopeType == RoleScopeType.BRANCH &&
                target.branchId?.let(visibility::canSee) == true
        )

private fun <T : Any> T?.orResourceNotFound(
    safeDetail: String = "The requested resource was not found.",
): T = this ?: throw ResourceNotFoundException(safeDetail = safeDetail)

/** The role a service act targets and who acts, for the shared transition path. */
private data class RoleTarget(
    val organisationId: UUID,
    val roleId: UUID,
    val actorId: UUID,
    val requestId: String?,
)

/** Who acts, in which organisation, and under which request, for an audit row. */
private data class RoleActor(
    val organisationId: UUID,
    val actorId: UUID,
    val requestId: String?,
)

/** The optional parts of a role audit row. */
private data class AuditExtras(
    val metadata: Map<String, String> = emptyMap(),
    val resourceType: String = "ROLE",
    val branchId: UUID? = null,
    val subjectUserId: UUID? = null,
)
