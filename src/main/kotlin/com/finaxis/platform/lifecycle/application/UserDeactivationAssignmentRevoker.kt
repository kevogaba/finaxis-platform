package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.persistence.UuidLockOrder
import org.springframework.stereotype.Component

/**
 * Revokes every active branch and role assignment left behind by a completed user deactivation.
 * Assignment mutation and audit are kept in this dedicated
 * collaborator so the generic FSM transition and [UserProvisioningService] stay free of
 * assignment side effects.
 */
@Component
class UserDeactivationAssignmentRevoker(
    private val reader: FoundationLifecycleReader,
    private val writer: FoundationLifecycleWriter,
    private val auditService: AuditService,
) {
    /** Revokes and audits every active assignment left behind by [command]'s deactivated user. */
    fun revoke(command: DeactivateUserCommand) {
        // Tenants in PostgreSQL's id order (UuidLockOrder), the one lock order every path shares.
        UuidLockOrder
            .sorted(reader.findOrganisationIdsForActiveUserAccess(command.userId))
            .flatMap { organisationId ->
                writer.revokeActiveAssignments(organisationId, command.userId).map { assignment ->
                    organisationId to assignment
                }
            }.forEach { (organisationId, assignment) ->
                auditService.record(
                    AuditCommand(
                        actorType = USER,
                        actorId = command.actorId.toString(),
                        tenantId = organisationId.toString(),
                        action = "user.deactivation_assignment_revoked",
                        resourceType = assignment.assignmentType,
                        resourceId = assignment.assignmentId.toString(),
                        branchId = assignment.branchId?.toString(),
                        outcome = AuditOutcome.SUCCESS,
                        reason = command.reason.value,
                        requestId = command.requestId,
                        metadata = mapOf(USER_ID to command.userId.toString()),
                        // The deactivated user whose assignment this ends, not the administrator.
                        subjectUserId = command.userId.toString(),
                    ),
                )
            }
    }

    private companion object {
        const val USER = "USER"
        const val USER_ID = "userId"
    }
}
