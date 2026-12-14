package com.finaxis.platform.iam.application.port.outbound

import com.finaxis.platform.iam.application.role.RoleScopeType
import com.finaxis.platform.iam.domain.MembershipStatus
import com.finaxis.platform.iam.domain.OrganisationStatus
import com.finaxis.platform.iam.domain.RoleStatus
import java.util.UUID

/** Outbound persistence contract for organisation-scoped role administration. */
interface IamAdministrationPersistence :
    RolePersistence,
    RolePermissionPersistence,
    RoleAssignmentPersistence

/** Persists organisation-scoped role definitions and lifecycle state. */
interface RolePersistence {
    /** Returns whether [roleCode] already belongs to [organisationId]. */
    fun roleCodeExists(
        organisationId: UUID,
        roleCode: String,
    ): Boolean

    /** Finds a role only when it belongs to [organisationId]. */
    fun findRole(
        organisationId: UUID,
        roleId: UUID,
    ): RoleSnapshot?

    /**
     * Finds a role like [findRole] and takes a row lock on it (`FOR NO KEY UPDATE`) that the
     * caller's transaction holds until it ends, so a concurrent composition of the same role
     * waits and then validates against what this one committed (ADR 0030 point 2). Every path
     * that changes the role's status, or creates an assignment to it, takes this lock before it
     * reads the status (ADR 0035), so an archive and an assignment serialise.
     * Must run inside a transaction.
     */
    fun lockRole(
        organisationId: UUID,
        roleId: UUID,
    ): RoleSnapshot?

    /** Creates an active tenant role and returns its identifier. */
    fun createRole(
        organisationId: UUID,
        roleCode: String,
        roleName: String,
        description: String?,
        actorId: UUID,
    ): UUID

    // Port signature shared by adapters and fakes; a parameter object is a separate change.

    /**
     * Updates mutable role fields using [rowVersion] for optimistic locking. A null [roleName] is
     * left unchanged; [description] is written, `null` included, only when [changesDescription].
     */
    @Suppress("LongParameterList")
    fun updateRole(
        organisationId: UUID,
        roleId: UUID,
        roleName: String?,
        changesDescription: Boolean,
        description: String?,
        rowVersion: Long,
        actorId: UUID,
    )

    /**
     * How many ACTIVE assignments [roleId] has in [organisationId], whatever the member or scope.
     * Archiving a role is refused while this is above zero, so the caller must hold the role's
     * lock ([lockRole]) for the answer to stay true until it commits.
     */
    fun countActiveAssignmentsForRole(
        organisationId: UUID,
        roleId: UUID,
    ): Long

    /** Changes the role status using [rowVersion] for optimistic locking. */
    fun setRoleStatus(
        organisationId: UUID,
        roleId: UUID,
        status: RoleStatus,
        rowVersion: Long,
        actorId: UUID,
    )
}

/** Resolves permission catalogue entries and role-permission mappings. */
interface RolePermissionPersistence {
    /** Resolves a global permission catalogue identifier by its stable code. */
    fun permissionIdByCode(permissionCode: String): UUID?

    /** Returns a permission risk level for audit-sensitive administration decisions. */
    fun permissionRiskLevel(permissionCode: String): String?

    /** Whether [permissionCode] is in the catalogue with status `ACTIVE`. */
    fun isActivePermission(permissionCode: String): Boolean

    /**
     * Codes of the `ACTIVE` catalogue permissions [roleId] holds. A deprecated or disabled code
     * grants nothing at runtime, so it is not listed.
     */
    fun activePermissionCodes(
        organisationId: UUID,
        roleId: UUID,
    ): Set<String>

    /**
     * The view codes the catalogue pairs with each of [permissionCodes]
     * (`permission_view_requirement`). A view, a context code or an unknown code is absent.
     */
    fun requiredViewCodes(permissionCodes: Collection<String>): Map<String, Set<String>>

    /** Grants a permission idempotently and returns whether a row was created. */
    fun grantPermission(
        organisationId: UUID,
        roleId: UUID,
        permissionId: UUID,
        actorId: UUID,
    ): Boolean

    /**
     * The code of the permission granted by the role-permission row [rolePermissionId], only when
     * that row is a grant of [roleId] in [organisationId]; null otherwise.
     */
    fun grantedPermissionCode(
        organisationId: UUID,
        roleId: UUID,
        rolePermissionId: UUID,
    ): String?

    /** Removes a role permission and returns whether an active mapping existed. */
    fun removePermission(
        organisationId: UUID,
        roleId: UUID,
        permissionId: UUID,
        actorId: UUID,
    ): Boolean
}

/** Persists organisation membership role assignments and the branch scope they require. */
interface RoleAssignmentPersistence {
    /** Finds a user's membership only inside [organisationId]. */
    fun membership(
        organisationId: UUID,
        userId: UUID,
    ): MembershipSnapshot?

    /** Returns the lifecycle status for [organisationId], or null when it is absent. */
    fun organisationStatus(organisationId: UUID): OrganisationStatus?

    /** Checks whether a user has an active branch assignment in the selected organisation. */
    fun hasActiveBranchAssignment(
        organisationId: UUID,
        userId: UUID,
        branchId: UUID,
    ): Boolean

    /**
     * Finds the role assignment [assignmentId] of [organisationId], whatever its status. For the
     * service's own authorised lookup: it is never returned to a caller.
     */
    fun findRoleAssignment(
        organisationId: UUID,
        assignmentId: UUID,
    ): RoleAssignmentTarget?

    /** Finds an active role assignment for the full scope key. */
    fun activeRoleAssignment(
        organisationId: UUID,
        userId: UUID,
        roleId: UUID,
        scopeType: RoleScopeType,
        branchId: UUID?,
    ): UUID?

    // Port signature shared by adapters and fakes; a parameter object is a separate change.

    /** Creates an active user-role assignment idempotently and returns its identifier. */
    @Suppress("LongParameterList")
    fun assignRole(
        organisationId: UUID,
        userId: UUID,
        roleId: UUID,
        scopeType: RoleScopeType,
        branchId: UUID?,
        actorId: UUID,
    ): UUID

    // Port signature shared by adapters and fakes; a parameter object is a separate change.

    /** Revokes one active user-role assignment in the selected organisation. */
    @Suppress("LongParameterList")
    fun revokeRole(
        organisationId: UUID,
        userId: UUID,
        roleId: UUID,
        scopeType: RoleScopeType,
        branchId: UUID?,
        actorId: UUID,
    ): Boolean

    /** Returns membership identifiers affected by changes to [roleId]. */
    fun membershipIdsWithRole(
        organisationId: UUID,
        roleId: UUID,
    ): List<UUID>
}

/** Minimal role projection required for organisation-bound administration decisions. */
data class RoleSnapshot(
    val id: UUID,
    val roleCode: String,
    val systemRole: Boolean,
    val status: RoleStatus,
    val rowVersion: Long,
)

/** The tuple of a role assignment row: who holds which role, and at what scope. */
data class RoleAssignmentTarget(
    val userId: UUID,
    val roleId: UUID,
    val scopeType: RoleScopeType,
    val branchId: UUID?,
)

/** Minimal membership projection required before assigning a role. */
data class MembershipSnapshot(
    val id: UUID,
    val status: MembershipStatus,
    val type: String,
)
