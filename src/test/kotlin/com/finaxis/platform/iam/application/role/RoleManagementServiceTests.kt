package com.finaxis.platform.iam.application.role

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditEvent
import com.finaxis.platform.common.audit.AuditEventRepository
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.transitions.ExternalizedTransitionEvent
import com.finaxis.platform.common.transitions.TransitionEvent
import com.finaxis.platform.common.transitions.TransitionEventPublisher
import com.finaxis.platform.common.transitions.TransitionExecutor
import com.finaxis.platform.common.transitions.TransitionLog
import com.finaxis.platform.common.transitions.TransitionLogRepository
import com.finaxis.platform.iam.application.authorization.EffectivePermissionResolver
import com.finaxis.platform.iam.application.authorization.PermissionCacheInvalidator
import com.finaxis.platform.iam.application.port.outbound.IamAdministrationPersistence
import com.finaxis.platform.iam.application.port.outbound.MembershipSnapshot
import com.finaxis.platform.iam.application.port.outbound.PermissionEffectAssignment
import com.finaxis.platform.iam.application.port.outbound.PermissionResolutionQueries
import com.finaxis.platform.iam.application.port.outbound.PermissionScope
import com.finaxis.platform.iam.application.port.outbound.RoleAssignmentTarget
import com.finaxis.platform.iam.application.port.outbound.RoleSnapshot
import com.finaxis.platform.iam.domain.MembershipStatus
import com.finaxis.platform.iam.domain.OrganisationStatus
import com.finaxis.platform.iam.domain.RoleStatus
import com.finaxis.platform.lifecycle.BranchVisibility
import com.finaxis.platform.lifecycle.PermissionGuard
import org.mockito.Mockito
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.kotlin.whenever
import org.springframework.cache.concurrent.ConcurrentMapCacheManager
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Exercises organisation-scoped role administration rules without infrastructure dependencies. */
@Suppress("LargeClass") // One fixture class holds the scenarios of the service under test.
class RoleManagementServiceTests {
    private val fixture = Fixture()

    /** Rejects a role code that already exists in the selected organisation. */
    @Test
    fun `create rejects duplicate role code in organisation`() {
        fixture.persistence.roleCodes += fixture.organisationId to "OPS"

        val exception =
            assertFailsWith<ConflictException> {
                fixture.service.createTenantRole(fixture.createRole(roleCode = "OPS"))
            }

        assertEquals("conflict", exception.code)
    }

    /** Creates a tenant role, returns its active status, and records the audit event. */
    @Test
    fun `create tenant role persists active role and audits creation`() {
        val result = fixture.service.createTenantRole(fixture.createRole(requestId = "req-create"))
        val audit = fixture.audits.events.single()

        assertEquals(RoleStatus.ACTIVE, result.status)
        assertTrue(fixture.organisationId to "OPS" in fixture.persistence.roleCodes)
        assertEquals("role.create", audit.action)
        // A role is tenant-wide: it is about no user.
        assertNull(audit.subjectUserId)
        assertEquals("req-create", audit.requestId)
    }

    /** Rejects incomplete role creation commands before persistence is touched. */
    @Test
    fun `create tenant role requires code and name`() {
        val blankCode =
            assertFailsWith<InvalidOperationException> {
                fixture.service.createTenantRole(fixture.createRole(roleCode = " "))
            }
        val blankName =
            assertFailsWith<InvalidOperationException> {
                fixture.service.createTenantRole(fixture.createRole(roleName = " "))
            }

        assertEquals("invalid_operation", blankCode.code)
        assertEquals("invalid_operation", blankName.code)
        assertTrue(fixture.persistence.roleCodes.isEmpty())
    }

    /** Updates mutable role metadata using the current row version and audits the change. */
    @Test
    fun `update tenant role changes mutable fields and returns current status`() {
        fixture.persistence.roles[fixture.roleId] =
            fixture.tenantRole().copy(status = RoleStatus.DISABLED, rowVersion = 7)

        val result =
            fixture.service.updateTenantRole(
                fixture.updateRole(roleName = "Updated Ops", requestId = "req-update"),
            )
        val audit = fixture.audits.events.single()

        assertEquals(RoleResult(fixture.roleId, RoleStatus.DISABLED), result)
        assertEquals(
            fixture.roleId to "Updated Ops",
            fixture.persistence.updatedRoles.single(),
        )
        assertEquals(7, fixture.persistence.updatedRowVersions.single())
        assertEquals("role.update", audit.action)
        assertEquals("req-update", audit.requestId)
    }

    /** A blank name is refused by the service too, before any write, as on create (#340). */
    @Test
    fun `update tenant role refuses a blank name before writing`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()

        assertFailsWith<InvalidOperationException> {
            fixture.service.updateTenantRole(fixture.updateRole(roleName = "\u00A0"))
        }

        assertTrue(fixture.persistence.updatedRoles.isEmpty())
        assertTrue(fixture.audits.events.isEmpty())
    }

    /** The description is written only when the command says it changes, null included (#340). */
    @Test
    fun `update tenant role clears the description only when asked`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()

        fixture.service.updateTenantRole(
            fixture.updateRole(roleName = null, changesDescription = true, description = null),
        )
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.service.updateTenantRole(
            fixture.updateRole(roleName = null, changesDescription = false, description = null),
        )

        assertEquals(
            listOf<Pair<Boolean, String?>>(true to null, false to null),
            fixture.persistence.updatedDescriptions,
        )
    }

    /** Rejects a missing role on the update path before audit or persistence writes. */
    @Test
    fun `update tenant role rejects unknown role`() {
        val exception =
            assertFailsWith<ResourceNotFoundException> {
                fixture.service.updateTenantRole(fixture.updateRole())
            }

        assertEquals("resource_not_found", exception.code)
        assertTrue(fixture.persistence.updatedRoles.isEmpty())
        assertTrue(fixture.audits.events.isEmpty())
    }

    /** Prevents system role mutations while allowing their runtime use. */
    @Test
    fun `system role cannot be updated activated deactivated or gain or lose a permission`() {
        fixture.persistence.roles[fixture.roleId] = fixture.systemRole()
        fixture.persistence.permissions["tenant.approve"] = fixture.permissionId

        listOf<() -> Unit>(
            { fixture.service.updateTenantRole(fixture.updateRole()) },
            { fixture.service.activateRole(fixture.activateRole()) },
            { fixture.service.deactivateRole(fixture.deactivateRole()) },
            { fixture.service.assignPermissionToRole(fixture.assignPermission()) },
            { fixture.service.removePermissionFromRole(fixture.removePermission()) },
        ).forEach { operation ->
            val exception = assertFailsWith<ConflictException> { operation() }
            assertEquals("conflict", exception.code)
        }
        assertTrue(fixture.persistence.grantedPermissions.isEmpty())
    }

    /** Rejects a role identifier that is not visible in the command organisation. */
    @Test
    fun `role not found in organisation rejects cross organisation changes`() {
        val exception =
            assertFailsWith<ResourceNotFoundException> {
                fixture.service.activateRole(
                    ActivateRole(fixture.organisationId, fixture.roleId, fixture.actorId),
                )
            }

        assertEquals("resource_not_found", exception.code)
    }

    /** Activates a mutable role, evicts affected memberships, and audits the lifecycle change. */
    @Test
    fun `activate role enables mutable role and evicts affected memberships`() {
        fixture.persistence.roles[fixture.roleId] =
            fixture.tenantRole().copy(status = RoleStatus.DISABLED, rowVersion = 3)
        fixture.persistence.membershipsWithRole[fixture.roleId] = listOf(fixture.membershipId)
        fixture.primePermissionCache(fixture.membershipId)

        val result = fixture.service.activateRole(fixture.activateRole(requestId = "req-active"))
        val audit = fixture.audits.events.single()

        assertEquals(RoleResult(fixture.roleId, RoleStatus.ACTIVE), result)
        assertEquals(
            fixture.roleId to RoleStatus.ACTIVE,
            fixture.persistence.statusChanges.single(),
        )
        assertEquals(3, fixture.persistence.statusRowVersions.single())
        assertNull(fixture.permissionCache.get(fixture.membershipId.toString() + ":none"))
        assertEquals("role.activate", audit.action)
        assertEquals("req-active", audit.requestId)
    }

    /** Deactivates a mutable role and evicts every membership that may have cached permissions. */
    @Test
    fun `deactivate role disables mutable role and evicts affected memberships`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole().copy(rowVersion = 5)
        fixture.persistence.membershipsWithRole[fixture.roleId] = listOf(fixture.membershipId)
        fixture.primePermissionCache(fixture.membershipId)

        val result =
            fixture.service.deactivateRole(fixture.deactivateRole(requestId = "req-disabled"))
        val audit = fixture.audits.events.single()

        assertEquals(RoleResult(fixture.roleId, RoleStatus.DISABLED), result)
        assertEquals(
            fixture.roleId to RoleStatus.DISABLED,
            fixture.persistence.statusChanges.single(),
        )
        assertEquals(5, fixture.persistence.statusRowVersions.single())
        assertNull(fixture.permissionCache.get(fixture.membershipId.toString() + ":none"))
        assertEquals("role.deactivate", audit.action)
    }

    /** The role is locked before its status is read, so a concurrent call sees the new state. */
    @Test
    fun `a status change locks the role before it decides`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()

        fixture.service.deactivateRole(fixture.deactivateRole())

        assertEquals("lock", fixture.persistence.calls.first())
    }

    /** A status change is legal from one state only: a repeat or a wrong-state call is a 409. */
    @Test
    fun `deactivating a role that is not active conflicts and writes nothing`() {
        listOf(RoleStatus.DISABLED, RoleStatus.ARCHIVED).forEach { status ->
            fixture.persistence.roles[fixture.roleId] = fixture.tenantRole().copy(status = status)

            val exception =
                assertFailsWith<ConflictException> {
                    fixture.service.deactivateRole(fixture.deactivateRole())
                }

            assertEquals("conflict", exception.code)
        }
        assertTrue(fixture.persistence.statusChanges.isEmpty())
        assertTrue(fixture.audits.events.isEmpty())
    }

    /** Only a disabled role is re-enabled; an active or archived one is never changed. */
    @Test
    fun `activating a role that is not disabled conflicts and writes nothing`() {
        listOf(RoleStatus.ACTIVE, RoleStatus.ARCHIVED).forEach { status ->
            fixture.persistence.roles[fixture.roleId] = fixture.tenantRole().copy(status = status)

            val exception =
                assertFailsWith<ConflictException> {
                    fixture.service.activateRole(fixture.activateRole())
                }

            assertEquals("conflict", exception.code)
        }
        assertTrue(fixture.persistence.statusChanges.isEmpty())
        assertTrue(fixture.audits.events.isEmpty())
    }

    /** Activate and deactivate write one log row each, with the edge's names. */
    @Test
    fun `a status change writes its transition log row and one audit row`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.membershipsWithRole[fixture.roleId] = listOf(fixture.membershipId)

        fixture.service.deactivateRole(fixture.deactivateRole(requestId = "req-d"))
        fixture.persistence.roles[fixture.roleId] =
            fixture.tenantRole().copy(status = RoleStatus.DISABLED)
        fixture.service.activateRole(fixture.activateRole(requestId = "req-a"))

        assertEquals(
            listOf(
                Triple("DEACTIVATE", "ACTIVE", "DISABLED"),
                Triple("ACTIVATE", "DISABLED", "ACTIVE"),
            ),
            fixture.logs.rows.map { Triple(it.transition, it.fromState, it.toState) },
        )
        assertEquals(
            fixture.organisationId.toString(),
            fixture.logs.rows
                .first()
                .metadata["organisationId"],
        )
        assertEquals(
            listOf("role.deactivate", "role.activate"),
            fixture.audits.events.map { it.action },
        )
        assertEquals(listOf("ROLE", "ROLE"), fixture.audits.events.map { it.resourceType })
    }

    /** An ACTIVE role with no assignment is archived: status, log row and one audit row. */
    @Test
    fun `archiving an active role with no assignment writes status, log row and audit row`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole().copy(rowVersion = 4)
        fixture.persistence.membershipsWithRole[fixture.roleId] = listOf(fixture.membershipId)
        fixture.primePermissionCache(fixture.membershipId)

        val result = fixture.service.archiveRole(fixture.archiveRole(requestId = "req-archive"))
        val audit = fixture.audits.events.single()
        val log = fixture.logs.rows.single()

        assertEquals(RoleResult(fixture.roleId, RoleStatus.ARCHIVED), result)
        assertEquals(
            fixture.roleId to RoleStatus.ARCHIVED,
            fixture.persistence.statusChanges.single(),
        )
        assertEquals(4, fixture.persistence.statusRowVersions.single())
        assertEquals(
            Triple("ARCHIVE", "ACTIVE", "ARCHIVED"),
            Triple(log.transition, log.fromState, log.toState),
        )
        assertEquals("role.archive", audit.action)
        assertEquals("req-archive", audit.requestId)
        assertEquals(fixture.roleId.toString(), audit.resourceId)
        assertNull(fixture.permissionCache.get(fixture.membershipId.toString() + ":none"))
    }

    /** A DISABLED role takes its own edge, and every archive is still the one audit action. */
    @Test
    fun `archiving a disabled role logs its own edge and audits role archive`() {
        fixture.persistence.roles[fixture.roleId] =
            fixture.tenantRole().copy(status = RoleStatus.DISABLED)

        fixture.service.archiveRole(fixture.archiveRole())

        val log = fixture.logs.rows.single()
        assertEquals(
            Triple("ARCHIVE_DISABLED", "DISABLED", "ARCHIVED"),
            Triple(log.transition, log.fromState, log.toState),
        )
        assertEquals(
            "role.archive",
            fixture.audits.events
                .single()
                .action,
        )
        assertEquals(
            "DISABLED",
            fixture.audits.events
                .single()
                .metadata["from"],
        )
    }

    /** The assignments are counted under the role lock, and a non-zero count is a 409 naming it. */
    @Test
    fun `archiving a role with active assignments conflicts naming the count and writes nothing`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.activeAssignmentCounts[fixture.roleId] = 3

        val exception =
            assertFailsWith<ConflictException> {
                fixture.service.archiveRole(
                    fixture.archiveRole(),
                )
            }

        assertEquals("conflict", exception.code)
        assertTrue("3 active assignments" in exception.safeDetail, exception.safeDetail)
        assertEquals(listOf("lock", "count"), fixture.persistence.calls)
        assertTrue(fixture.persistence.statusChanges.isEmpty())
        assertTrue(fixture.logs.rows.isEmpty())
        assertTrue(fixture.audits.events.isEmpty())
    }

    /** One assignment reads as the singular. */
    @Test
    fun `the count is singular for one assignment`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.activeAssignmentCounts[fixture.roleId] = 1

        val exception =
            assertFailsWith<ConflictException> {
                fixture.service.archiveRole(
                    fixture.archiveRole(),
                )
            }

        assertTrue("1 active assignment;" in exception.safeDetail, exception.safeDetail)
    }

    /** A system role, an unknown role and an archived role are refused before any write. */
    @Test
    fun `archiving a system role, an unknown role or an archived role is refused`() {
        assertFailsWith<ResourceNotFoundException> {
            fixture.service.archiveRole(fixture.archiveRole())
        }

        fixture.persistence.roles[fixture.roleId] = fixture.systemRole()
        assertFailsWith<ConflictException> { fixture.service.archiveRole(fixture.archiveRole()) }

        fixture.persistence.roles[fixture.roleId] =
            fixture.tenantRole().copy(status = RoleStatus.ARCHIVED)
        assertFailsWith<ConflictException> { fixture.service.archiveRole(fixture.archiveRole()) }

        assertTrue(fixture.persistence.statusChanges.isEmpty())
        assertTrue(fixture.logs.rows.isEmpty())
        assertTrue(fixture.audits.events.isEmpty())
    }

    /** The caller is authorised first, naming the code, before the role is looked up. */
    @Test
    fun `archiving is refused before any lookup without the permission`() {
        doThrow(MissingPermissionException("role.archive"))
            .`when`(fixture.permissionGuard)
            .requireTenantPermission(fixture.actorId, fixture.organisationId, "role.archive")

        assertFailsWith<MissingPermissionException> {
            fixture.service.archiveRole(fixture.archiveRole())
        }

        assertTrue(fixture.persistence.calls.isEmpty())
    }

    /** Nothing leaves ARCHIVED: activate, deactivate and a second archive are all 409. */
    @Test
    fun `no transition leaves archived`() {
        fixture.persistence.roles[fixture.roleId] =
            fixture.tenantRole().copy(status = RoleStatus.ARCHIVED)

        listOf<() -> Unit>(
            { fixture.service.activateRole(fixture.activateRole()) },
            { fixture.service.deactivateRole(fixture.deactivateRole()) },
            { fixture.service.archiveRole(fixture.archiveRole()) },
        ).forEach { operation ->
            assertFailsWith<ConflictException> { operation() }
        }
        assertTrue(fixture.persistence.statusChanges.isEmpty())
    }

    /** An archived role is final: its metadata and permissions are not edited. */
    @Test
    fun `an archived role refuses metadata and permission edits`() {
        fixture.persistence.roles[fixture.roleId] =
            fixture.tenantRole().copy(status = RoleStatus.ARCHIVED)
        fixture.persistence.permissions["tenant.approve"] = fixture.permissionId

        listOf<() -> Unit>(
            { fixture.service.updateTenantRole(fixture.updateRole()) },
            { fixture.service.assignPermissionToRole(fixture.assignPermission()) },
            { fixture.service.removePermissionFromRole(fixture.removePermission()) },
        ).forEach { operation ->
            val exception = assertFailsWith<ConflictException> { operation() }
            assertTrue("archived" in exception.safeDetail, exception.safeDetail)
        }
        assertTrue(fixture.persistence.updatedRoles.isEmpty())
        assertTrue(fixture.persistence.grantedPermissions.isEmpty())
        assertTrue(fixture.persistence.removedPermissions.isEmpty())
    }

    /** Assigning takes the role lock before it reads the status it decides on (ADR 0035). */
    @Test
    fun `assigning a role locks the role before it decides`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.memberships[fixture.userId] = fixture.activeMembership()

        fixture.service.assignRoleToUser(fixture.assignRole())

        assertEquals("lock", fixture.persistence.calls.first())
    }

    /** A role archived by a transaction that committed first is refused, not assigned. */
    @Test
    fun `assigning an archived role is an invalid operation`() {
        fixture.persistence.roles[fixture.roleId] =
            fixture.tenantRole().copy(status = RoleStatus.ARCHIVED)
        fixture.persistence.memberships[fixture.userId] = fixture.activeMembership()

        assertFailsWith<InvalidOperationException> {
            fixture.service.assignRoleToUser(fixture.assignRole())
        }

        assertTrue(fixture.persistence.assignedScopes.isEmpty())
    }

    /** Records permission grants and invalidates every membership that receives the role. */
    @Test
    fun `assigning permission audits and evicts memberships with the role`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.permissions["tenant.approve"] = fixture.permissionId
        fixture.persistence.riskLevels["tenant.approve"] = "CRITICAL"
        fixture.persistence.membershipsWithRole[fixture.roleId] = listOf(fixture.membershipId)
        fixture.primePermissionCache(fixture.membershipId)

        fixture.service.assignPermissionToRole(
            AssignPermissionToRole(
                fixture.organisationId,
                fixture.roleId,
                "tenant.approve",
                fixture.actorId,
            ),
        )
        val audit = fixture.audits.events.single()

        assertEquals(
            "role.assign_permission",
            audit.action,
        )
        assertEquals(
            mapOf("permissionCode" to "tenant.approve", "riskLevel" to "CRITICAL"),
            audit.metadata,
        )
        assertNull(fixture.permissionCache.get(fixture.membershipId.toString() + ":none"))
    }

    /** Uses UNKNOWN risk metadata when the permission catalogue lacks an explicit risk level. */
    @Test
    fun `assigning permission records unknown risk when metadata is absent`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.permissions["tenant.read"] = fixture.permissionId

        fixture.service.assignPermissionToRole(
            AssignPermissionToRole(
                fixture.organisationId,
                fixture.roleId,
                "tenant.read",
                fixture.actorId,
            ),
        )
        val audit = fixture.audits.events.single()

        assertEquals(fixture.permissionId, fixture.persistence.grantedPermissions.single())
        assertEquals(
            mapOf("permissionCode" to "tenant.read", "riskLevel" to "UNKNOWN"),
            audit.metadata,
        )
    }

    /** Rejects permission grants when the permission code is outside the catalogue. */
    @Test
    fun `assigning permission rejects unknown permission code`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()

        val exception =
            assertFailsWith<ResourceNotFoundException> {
                fixture.service.assignPermissionToRole(
                    AssignPermissionToRole(
                        fixture.organisationId,
                        fixture.roleId,
                        "missing.permission",
                        fixture.actorId,
                    ),
                )
            }

        assertEquals("resource_not_found", exception.code)
        assertTrue(fixture.persistence.grantedPermissions.isEmpty())
        assertTrue(fixture.audits.events.isEmpty())
    }

    /** Removes a permission from a mutable role and clears permission caches for assigned users. */
    @Test
    fun `remove permission from role revokes catalogue permission and audits removal`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.permissions["tenant.approve"] = fixture.permissionId
        fixture.persistence.membershipsWithRole[fixture.roleId] = listOf(fixture.membershipId)
        fixture.primePermissionCache(fixture.membershipId)

        fixture.service.removePermissionFromRole(
            fixture.removePermission(requestId = "req-remove"),
        )
        val audit = fixture.audits.events.single()

        assertEquals(fixture.permissionId, fixture.persistence.removedPermissions.single())
        assertNull(fixture.permissionCache.get(fixture.membershipId.toString() + ":none"))
        assertEquals("role.remove_permission", audit.action)
        assertEquals(
            mapOf("permissionCode" to "tenant.approve"),
            audit.metadata,
        )
        assertEquals("req-remove", audit.requestId)
    }

    /** Rejects permission removal when the permission code is outside the catalogue. */
    @Test
    fun `remove permission from role rejects unknown permission code`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()

        val exception =
            assertFailsWith<ResourceNotFoundException> {
                fixture.service.removePermissionFromRole(fixture.removePermission())
            }

        assertEquals("resource_not_found", exception.code)
        assertTrue(fixture.persistence.removedPermissions.isEmpty())
        assertTrue(fixture.audits.events.isEmpty())
    }

    /** Refuses a mutation whose view the role lacks, listing it with the code that needs it. */
    @Test
    fun `assigning a mutation without its view is refused before anything is written`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.permissions["branch.suspend"] = fixture.permissionId
        fixture.persistence.requirements["branch.suspend"] = setOf("branch.view")

        val exception =
            assertFailsWith<InvalidRequestException> {
                fixture.service.assignPermissionToRole(
                    AssignPermissionToRole(
                        fixture.organisationId,
                        fixture.roleId,
                        "branch.suspend",
                        fixture.actorId,
                    ),
                )
            }

        assertEquals("validation_failed", exception.code)
        assertEquals(
            "Missing view permissions: branch.view (required by branch.suspend).",
            exception.safeDetail,
        )
        assertTrue(fixture.persistence.grantedPermissions.isEmpty())
        assertTrue(fixture.audits.events.isEmpty())
    }

    /** Lists every missing view, not just the first. */
    @Test
    fun `assigning a mutation lists every missing view`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.permissions["user.invite"] = fixture.permissionId
        fixture.persistence.requirements["user.invite"] = setOf("membership.view", "user.view")
        fixture.persistence.heldCodes += "role.view"

        val exception =
            assertFailsWith<InvalidRequestException> {
                fixture.service.assignPermissionToRole(
                    AssignPermissionToRole(
                        fixture.organisationId,
                        fixture.roleId,
                        "user.invite",
                        fixture.actorId,
                    ),
                )
            }

        assertEquals(
            "Missing view permissions: membership.view (required by user.invite); " +
                "user.view (required by user.invite).",
            exception.safeDetail,
        )
    }

    /** A mutation whose own views are held is granted, whatever else the role is missing. */
    @Test
    fun `assigning a mutation checks only its own views so a legacy role can be repaired`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.permissions["branch.suspend"] = fixture.permissionId
        fixture.persistence.requirements["branch.suspend"] = setOf("branch.view")
        fixture.persistence.requirements["user.approve"] = setOf("membership.view")
        fixture.persistence.heldCodes += setOf("user.approve", "branch.view")

        fixture.service.assignPermissionToRole(
            AssignPermissionToRole(
                fixture.organisationId,
                fixture.roleId,
                "branch.suspend",
                fixture.actorId,
            ),
        )

        assertEquals(listOf(fixture.permissionId), fixture.persistence.grantedPermissions)
    }

    /** Re-granting a held mutation is an idempotent no-op, even on a violating role. */
    @Test
    fun `re-granting a held mutation is not validated`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.permissions["branch.suspend"] = fixture.permissionId
        fixture.persistence.requirements["branch.suspend"] = setOf("branch.view")
        fixture.persistence.heldCodes += "branch.suspend"

        fixture.service.assignPermissionToRole(
            AssignPermissionToRole(
                fixture.organisationId,
                fixture.roleId,
                "branch.suspend",
                fixture.actorId,
            ),
        )

        assertEquals(listOf(fixture.permissionId), fixture.persistence.grantedPermissions)
    }

    /** A mutation that is not ACTIVE grants nothing, so its views are not required. */
    @Test
    fun `granting a mutation that is not active is not validated`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.permissions["branch.activate"] = fixture.permissionId
        fixture.persistence.requirements["branch.activate"] = setOf("branch.view")
        fixture.persistence.inactiveCodes += "branch.activate"

        fixture.service.assignPermissionToRole(
            AssignPermissionToRole(
                fixture.organisationId,
                fixture.roleId,
                "branch.activate",
                fixture.actorId,
            ),
        )

        assertEquals(listOf(fixture.permissionId), fixture.persistence.grantedPermissions)
    }

    /** Adding a view never fails, even for a role that is already missing others. */
    @Test
    fun `assigning a view always succeeds`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.permissions["branch.view"] = fixture.permissionId
        fixture.persistence.requirements["branch.suspend"] = setOf("branch.view")
        fixture.persistence.heldCodes += "branch.suspend"

        fixture.service.assignPermissionToRole(
            AssignPermissionToRole(
                fixture.organisationId,
                fixture.roleId,
                "branch.view",
                fixture.actorId,
            ),
        )

        assertEquals(listOf(fixture.permissionId), fixture.persistence.grantedPermissions)
    }

    /** The role row is locked before the held set is read and before anything is written. */
    @Test
    fun `assign and remove lock the role row before reading or writing`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.permissions["tenant.approve"] = fixture.permissionId

        fixture.service.assignPermissionToRole(fixture.assignPermission())
        assertEquals(listOf("lock", "held", "grant"), fixture.persistence.calls)

        fixture.persistence.calls.clear()
        fixture.service.removePermissionFromRole(fixture.removePermission())
        assertEquals(listOf("lock", "grant-row", "held", "remove"), fixture.persistence.calls)
    }

    /** Refuses removing a view that a held mutation needs, naming the dependants. */
    @Test
    fun `removing a view a held mutation needs is refused naming the dependants`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.permissions["branch.view"] = fixture.permissionId
        fixture.persistence.requirements["branch.suspend"] = setOf("branch.view")
        fixture.persistence.requirements["branch.close"] = setOf("branch.view")
        fixture.persistence.heldCodes += setOf("branch.view", "branch.suspend", "branch.close")

        val exception =
            assertFailsWith<InvalidRequestException> {
                fixture.service.removePermissionFromRole(fixture.removePermission("branch.view"))
            }

        assertEquals("validation_failed", exception.code)
        assertEquals(
            "Permission branch.view is required by held permissions: " +
                "branch.close, branch.suspend.",
            exception.safeDetail,
        )
        assertTrue(fixture.persistence.removedPermissions.isEmpty())
        assertTrue(fixture.audits.events.isEmpty())
    }

    /** Removing a mutation, an unneeded view or a context code never fails. */
    @Test
    fun `removing a mutation or an unneeded view succeeds`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.permissions["branch.suspend"] = fixture.permissionId
        fixture.persistence.permissions["user.view"] = fixture.permissionId
        fixture.persistence.requirements["branch.suspend"] = setOf("branch.view")
        fixture.persistence.heldCodes += setOf("branch.view", "branch.suspend", "user.view")

        fixture.service.removePermissionFromRole(fixture.removePermission("branch.suspend"))
        fixture.service.removePermissionFromRole(fixture.removePermission("user.view"))

        assertEquals(2, fixture.persistence.removedPermissions.size)
    }

    /** Requires an active organisation membership before a user can receive a role. */
    @Test
    fun `assigning role requires a non revoked membership`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()

        val missing =
            assertFailsWith<ResourceNotFoundException> {
                fixture.service.assignRoleToUser(fixture.assignRole())
            }
        assertEquals("resource_not_found", missing.code)

        fixture.persistence.memberships[fixture.userId] =
            MembershipSnapshot(fixture.membershipId, MembershipStatus.REVOKED, "STAFF")
        val revoked =
            assertFailsWith<ConflictException> {
                fixture.service.assignRoleToUser(fixture.assignRole())
            }
        assertEquals("conflict", revoked.code)
    }

    /** Requires an active organisation before a user can receive a role. */
    @Test
    fun `assigning role requires an active organisation`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.memberships[fixture.userId] = fixture.activeMembership()
        fixture.persistence.currentOrganisationStatus = OrganisationStatus.SUSPENDED

        val exception =
            assertFailsWith<ConflictException> {
                fixture.service.assignRoleToUser(fixture.assignRole())
            }

        assertEquals("conflict", exception.code)
    }

    /** A role that grants nothing is not assignable: it would start granting when re-enabled. */
    @Test
    fun `assigning a role that is not active is an invalid operation and writes nothing`() {
        fixture.persistence.memberships[fixture.userId] = fixture.activeMembership()
        listOf(RoleStatus.DISABLED, RoleStatus.ARCHIVED).forEach { status ->
            fixture.persistence.roles[fixture.roleId] = fixture.tenantRole().copy(status = status)

            val exception =
                assertFailsWith<InvalidOperationException> {
                    fixture.service.assignRoleToUser(fixture.assignRole())
                }

            assertEquals("invalid_operation", exception.code)
        }
        assertTrue(fixture.persistence.assignedScopes.isEmpty())
        assertTrue(fixture.audits.events.isEmpty())
    }

    /** Repeating an assignment that exists stays idempotent even if its role has been disabled. */
    @Test
    fun `repeating an existing assignment of a disabled role returns it and writes nothing`() {
        fixture.persistence.roles[fixture.roleId] =
            fixture.tenantRole().copy(status = RoleStatus.DISABLED)
        fixture.persistence.memberships[fixture.userId] = fixture.activeMembership()
        fixture.persistence.activeAssignments += fixture.assignmentId

        val result = fixture.service.assignRoleToUser(fixture.assignRole())

        assertEquals(RoleAssignmentResult(fixture.assignmentId, "ACTIVE"), result)
        assertTrue(fixture.persistence.assignedScopes.isEmpty())
        assertTrue(fixture.audits.events.isEmpty())
    }

    /** Authorisation precedes every lookup: an unauthorised caller learns nothing about the ids. */
    @Test
    fun `assigning a role is refused before any lookup without the permission`() {
        doThrow(MissingPermissionException("user.assign_role"))
            .`when`(fixture.permissionGuard)
            .requireTenantPermission(fixture.actorId, fixture.organisationId, "user.assign_role")

        // Nothing is seeded, so a lookup first would have answered 404 for the membership.
        assertFailsWith<MissingPermissionException> {
            fixture.service.assignRoleToUser(fixture.assignRole())
        }

        assertTrue(fixture.persistence.assignedScopes.isEmpty())
    }

    /** A self-assignment needs user.assign_self, even when the assignment already exists (#342). */
    @Test
    fun `assigning a role to yourself needs user assign self`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.memberships[fixture.actorId] = fixture.activeMembership()
        // An existing assignment would be a 201 replay; the refusal comes before that shortcut.
        fixture.persistence.activeAssignments += fixture.assignmentId
        doThrow(MissingPermissionException(SELF_ASSIGN))
            .`when`(fixture.permissionGuard)
            .requireTenantPermission(fixture.actorId, fixture.organisationId, SELF_ASSIGN)

        assertFailsWith<MissingPermissionException> {
            fixture.service.assignRoleToUser(selfAssignment())
        }

        assertTrue(fixture.persistence.assignedScopes.isEmpty())
        assertTrue(fixture.audits.events.isEmpty())
    }

    /**
     * The self check runs before any lookup: with no membership and no role seeded, a lookup first
     * would answer 404 instead (#342, ADR 0044 decision 3).
     */
    @Test
    fun `a self-assignment is refused before any lookup`() {
        doThrow(MissingPermissionException(SELF_ASSIGN))
            .`when`(fixture.permissionGuard)
            .requireTenantPermission(fixture.actorId, fixture.organisationId, SELF_ASSIGN)

        val refusal =
            assertFailsWith<MissingPermissionException> {
                fixture.service.assignRoleToUser(selfAssignment())
            }

        assertEquals(SELF_ASSIGN, refusal.permissionCode)
    }

    /** The route's own permission is still checked first, so it is the one a caller is told. */
    @Test
    fun `a self-assignment without user assign role is refused for that first`() {
        doThrow(MissingPermissionException("user.assign_role"))
            .`when`(fixture.permissionGuard)
            .requireTenantPermission(fixture.actorId, fixture.organisationId, "user.assign_role")
        doThrow(MissingPermissionException(SELF_ASSIGN))
            .`when`(fixture.permissionGuard)
            .requireTenantPermission(fixture.actorId, fixture.organisationId, SELF_ASSIGN)

        val refusal =
            assertFailsWith<MissingPermissionException> {
                fixture.service.assignRoleToUser(selfAssignment())
            }

        assertEquals("user.assign_role", refusal.permissionCode)
    }

    /** The seeded administrator holds user.assign_self and may assign a role to themselves. */
    @Test
    fun `an administrator may assign a role to themselves`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.memberships[fixture.actorId] = fixture.activeMembership()

        fixture.service.assignRoleToUser(selfAssignment())

        assertEquals(RoleScopeType.TENANT to null, fixture.persistence.assignedScopes.single())
        verify(fixture.permissionGuard)
            .requireTenantPermission(fixture.actorId, fixture.organisationId, SELF_ASSIGN)
    }

    /** Assigning someone else never asks for user.assign_self. */
    @Test
    fun `assigning someone else never asks for user assign self`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.memberships[fixture.userId] = fixture.activeMembership()

        fixture.service.assignRoleToUser(fixture.assignRole())

        verify(fixture.permissionGuard, Mockito.never())
            .requireTenantPermission(fixture.actorId, fixture.organisationId, SELF_ASSIGN)
    }

    /** The bypass can't be delegated: no API path grants user.assign_self to a role (#342). */
    @Test
    fun `user assign self cannot be granted to a role`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.permissions[SELF_ASSIGN] = fixture.permissionId

        val refusal =
            assertFailsWith<InvalidOperationException> {
                fixture.service.assignPermissionToRole(
                    AssignPermissionToRole(
                        fixture.organisationId,
                        fixture.roleId,
                        SELF_ASSIGN,
                        fixture.actorId,
                    ),
                )
            }

        assertEquals(
            "user.assign_self is held only by the seeded administrator roles and cannot be " +
                "granted.",
            refusal.safeDetail,
        )
        assertTrue(fixture.persistence.grantedPermissions.isEmpty())
        assertTrue(fixture.audits.events.isEmpty())
    }

    /**
     * Adding a permission to a role you hold adds to your own access, so it needs
     * user.assign_self too (#342, ADR 0044); nothing is granted or audited without it.
     */
    @Test
    fun `adding a permission to a role you hold needs user assign self`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.permissions["tenant.approve"] = fixture.permissionId
        fixture.persistence.memberships[fixture.actorId] = fixture.activeMembership()
        fixture.persistence.membershipsWithRole[fixture.roleId] = listOf(fixture.membershipId)
        doThrow(MissingPermissionException(SELF_ASSIGN))
            .`when`(fixture.permissionGuard)
            .requireTenantPermission(fixture.actorId, fixture.organisationId, SELF_ASSIGN)

        val refusal =
            assertFailsWith<MissingPermissionException> {
                fixture.service.assignPermissionToRole(fixture.assignPermission())
            }

        assertEquals(SELF_ASSIGN, refusal.permissionCode)
        assertTrue(fixture.persistence.grantedPermissions.isEmpty())
        assertTrue(fixture.audits.events.isEmpty())
    }

    /** The seeded administrator may add a permission to a role they hold. */
    @Test
    fun `an administrator may add a permission to a role they hold`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.permissions["tenant.approve"] = fixture.permissionId
        fixture.persistence.memberships[fixture.actorId] = fixture.activeMembership()
        fixture.persistence.membershipsWithRole[fixture.roleId] = listOf(fixture.membershipId)

        fixture.service.assignPermissionToRole(fixture.assignPermission())

        assertEquals(fixture.permissionId, fixture.persistence.grantedPermissions.single())
        verify(fixture.permissionGuard)
            .requireTenantPermission(fixture.actorId, fixture.organisationId, SELF_ASSIGN)
    }

    /** Composing a role someone else holds is unchanged, and so is removing from a held one. */
    @Test
    fun `composing a role you do not hold or removing from one you do never asks for it`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.permissions["tenant.approve"] = fixture.permissionId
        fixture.persistence.memberships[fixture.actorId] = fixture.activeMembership()
        // Someone else's membership holds it.
        fixture.persistence.membershipsWithRole[fixture.roleId] = listOf(uuidV7())

        fixture.service.assignPermissionToRole(fixture.assignPermission())
        fixture.persistence.membershipsWithRole[fixture.roleId] = listOf(fixture.membershipId)
        fixture.service.removePermissionFromRole(fixture.removePermission())

        assertEquals(fixture.permissionId, fixture.persistence.grantedPermissions.single())
        assertEquals(fixture.permissionId, fixture.persistence.removedPermissions.single())
        verify(fixture.permissionGuard, Mockito.never())
            .requireTenantPermission(fixture.actorId, fixture.organisationId, SELF_ASSIGN)
    }

    /**
     * Reactivating a DISABLED role you hold gives its permissions back, so it needs
     * user.assign_self too (#342, ADR 0044); the role stays disabled without it.
     */
    @Test
    fun `reactivating a role you hold needs user assign self`() {
        fixture.persistence.roles[fixture.roleId] =
            fixture.tenantRole().copy(status = RoleStatus.DISABLED)
        fixture.persistence.memberships[fixture.actorId] = fixture.activeMembership()
        fixture.persistence.membershipsWithRole[fixture.roleId] = listOf(fixture.membershipId)
        doThrow(MissingPermissionException(SELF_ASSIGN))
            .`when`(fixture.permissionGuard)
            .requireTenantPermission(fixture.actorId, fixture.organisationId, SELF_ASSIGN)

        val refusal =
            assertFailsWith<MissingPermissionException> {
                fixture.service.activateRole(fixture.activateRole())
            }

        assertEquals(SELF_ASSIGN, refusal.permissionCode)
        assertTrue(fixture.persistence.statusChanges.isEmpty())
        assertTrue(fixture.audits.events.isEmpty())
    }

    /** The seeded administrator may reactivate a role they hold. */
    @Test
    fun `an administrator may reactivate a role they hold`() {
        fixture.persistence.roles[fixture.roleId] =
            fixture.tenantRole().copy(status = RoleStatus.DISABLED)
        fixture.persistence.memberships[fixture.actorId] = fixture.activeMembership()
        fixture.persistence.membershipsWithRole[fixture.roleId] = listOf(fixture.membershipId)

        val result = fixture.service.activateRole(fixture.activateRole())

        assertEquals(RoleResult(fixture.roleId, RoleStatus.ACTIVE), result)
        verify(fixture.permissionGuard)
            .requireTenantPermission(fixture.actorId, fixture.organisationId, SELF_ASSIGN)
    }

    /** Deactivating a role you hold, or reactivating one you do not, never asks for it. */
    @Test
    fun `deactivating a held role or reactivating another never asks for user assign self`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.memberships[fixture.actorId] = fixture.activeMembership()
        fixture.persistence.membershipsWithRole[fixture.roleId] = listOf(fixture.membershipId)

        fixture.service.deactivateRole(fixture.deactivateRole())
        fixture.persistence.roles[fixture.roleId] =
            fixture.tenantRole().copy(status = RoleStatus.DISABLED)
        fixture.persistence.membershipsWithRole[fixture.roleId] = listOf(uuidV7())
        fixture.service.activateRole(fixture.activateRole())

        assertEquals(2, fixture.persistence.statusChanges.size)
        verify(fixture.permissionGuard, Mockito.never())
            .requireTenantPermission(fixture.actorId, fixture.organisationId, SELF_ASSIGN)
    }

    private fun selfAssignment() =
        AssignRoleToUser(
            fixture.organisationId,
            fixture.actorId,
            fixture.roleId,
            RoleScopeType.TENANT,
            null,
            fixture.actorId,
            null,
        )

    /** Assigns tenant-scoped roles without a branch and clears the membership permission cache. */
    @Test
    fun `assigning tenant scoped role persists assignment and emits audit metadata`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.memberships[fixture.userId] = fixture.activeMembership()
        fixture.primePermissionCache(fixture.membershipId)

        val result = fixture.service.assignRoleToUser(fixture.assignRole(requestId = "req-assign"))
        val audit = fixture.audits.events.single()

        assertEquals(RoleAssignmentResult(fixture.assignmentId, "ACTIVE"), result)
        assertEquals(RoleScopeType.TENANT to null, fixture.persistence.assignedScopes.single())
        assertNull(fixture.permissionCache.get(fixture.membershipId.toString() + ":none"))
        assertEquals("user.assign_role", audit.action)
        assertEquals(
            mapOf(
                "organisationId" to fixture.organisationId.toString(),
                "roleId" to fixture.roleId.toString(),
                "scopeType" to "TENANT",
            ),
            audit.metadata,
        )
        assertEquals("req-assign", audit.requestId)
        // The assignee is the subject; the administrator who assigned the role is only the actor.
        assertEquals(fixture.userId.toString(), audit.subjectUserId)
        assertEquals(fixture.actorId.toString(), audit.actorId)
    }

    /** Assigns branch-scoped roles only when the user already has active branch access. */
    @Test
    fun `assigning branch scoped role requires and records active branch assignment`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.memberships[fixture.userId] = fixture.activeMembership()
        fixture.persistence.activeBranchAssignments += fixture.branchId

        val result =
            fixture.service.assignRoleToUser(
                fixture.assignRole(
                    scopeType = RoleScopeType.BRANCH,
                    branchId = fixture.branchId,
                ),
            )

        assertEquals(RoleAssignmentResult(fixture.assignmentId, "ACTIVE"), result)
        assertEquals(
            RoleScopeType.BRANCH to fixture.branchId,
            fixture.persistence.assignedScopes.single(),
        )
        val event = assertIs<ExternalizedTransitionEvent>(fixture.events.events.single())
        val audit = fixture.audits.events.single()
        assertEquals(fixture.branchId.toString(), event.metadata["branchId"])
        assertEquals("BRANCH", audit.metadata["scopeType"])
        verify(fixture.permissionGuard).requireBranchPermission(
            fixture.actorId,
            fixture.organisationId,
            fixture.branchId,
            "user.assign_role",
        )
    }

    /** Requires branch access for branch-scoped roles and forbids a branch for tenant scope. */
    @Test
    fun `role assignment validates branch and tenant scopes`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.memberships[fixture.userId] = fixture.activeMembership()

        val missingBranch =
            assertFailsWith<InvalidRequestException> {
                fixture.service.assignRoleToUser(
                    fixture.assignRole(scopeType = RoleScopeType.BRANCH),
                )
            }
        assertEquals("validation_failed", missingBranch.code)
        assertEquals(
            "A branch-scoped role assignment requires a branch.",
            missingBranch.safeDetail,
        )
        assertTrue(fixture.persistence.assignedScopes.isEmpty())

        val unassignedBranch =
            assertFailsWith<ConflictException> {
                fixture.service.assignRoleToUser(
                    fixture.assignRole(
                        scopeType = RoleScopeType.BRANCH,
                        branchId = fixture.branchId,
                    ),
                )
            }
        assertEquals("conflict", unassignedBranch.code)

        val tenantWithBranch =
            assertFailsWith<InvalidOperationException> {
                fixture.service.assignRoleToUser(
                    fixture.assignRole(
                        scopeType = RoleScopeType.TENANT,
                        branchId = fixture.branchId,
                    ),
                )
            }
        assertEquals("invalid_operation", tenantWithBranch.code)
    }

    /** A caller that skipped request validation still gets a 400, never an unchecked failure. */
    @Test
    fun `revoking a branch scoped role without a branch is a validation error`() {
        val failure =
            assertFailsWith<InvalidRequestException> {
                fixture.service.revokeRoleFromUser(fixture.revokeRole(RoleScopeType.BRANCH))
            }

        assertEquals("validation_failed", failure.code)
        assertEquals(0, fixture.persistence.revokeCalls)
    }

    /** Treats an existing active assignment as an idempotent no-op with no second event. */
    @Test
    fun `duplicate active role assignment is idempotent`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.memberships[fixture.userId] = fixture.activeMembership()
        fixture.persistence.activeAssignments += fixture.assignmentId

        val result = fixture.service.assignRoleToUser(fixture.assignRole())

        assertEquals(fixture.assignmentId, result.assignmentId)
        assertTrue(fixture.events.events.isEmpty())
        assertTrue(fixture.audits.events.isEmpty())
    }

    /** Audits and externalizes role assignments and revocations through the durable targets. */
    @Test
    fun `assign and revoke emit expected durable events and audit records`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.memberships[fixture.userId] = fixture.activeMembership()

        fixture.service.assignRoleToUser(fixture.assignRole())
        fixture.persistence.activeAssignments += fixture.assignmentId
        fixture.service.revokeRoleFromUser(fixture.revokeRole())

        val assigned = assertIs<ExternalizedTransitionEvent>(fixture.events.events.first())
        val revoked = assertIs<ExternalizedTransitionEvent>(fixture.events.events.last())
        assertEquals("finaxis.iam.user.role-assigned", assigned.target)
        assertEquals("finaxis.iam.user.role-revoked", revoked.target)
        assertEquals("USER_ROLE_ASSIGNMENT", assigned.aggregateType)
        assertEquals("${fixture.userId}:${fixture.roleId}:TENANT", assigned.aggregateId)
        assertEquals("INACTIVE", assigned.fromState)
        assertEquals("ACTIVE", assigned.toState)
        assertEquals("ACTIVE", revoked.fromState)
        assertEquals("REVOKED", revoked.toState)
        assertEquals(
            listOf("user.assign_role", "user.revoke_role"),
            fixture.audits.events.map(AuditEvent::action),
        )
        assertEquals(
            listOf(fixture.userId.toString(), fixture.userId.toString()),
            fixture.audits.events.map(AuditEvent::subjectUserId),
        )
    }

    /** Leaves persistence, audit, and event state unchanged when no active assignment exists. */
    @Test
    fun `revoking nonexistent assignment is a no op`() {
        fixture.service.revokeRoleFromUser(fixture.revokeRole())

        assertTrue(fixture.events.events.isEmpty())
        assertTrue(fixture.audits.events.isEmpty())
        assertEquals(0, fixture.persistence.revokeCalls)
    }

    /** The permission check precedes the grant lookup, so a refused caller learns nothing of it. */
    @Test
    fun `removing a permission is authorised before the grant is read`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.permissions["tenant.approve"] = fixture.permissionId
        val command = fixture.removePermission()
        doThrow(MissingPermissionException("role.view"))
            .`when`(fixture.permissionGuard)
            .requireTenantPermission(
                fixture.actorId,
                fixture.organisationId,
                "role.remove_permission",
            )

        val refusal =
            assertFailsWith<MissingPermissionException> {
                fixture.service.removePermissionFromRole(command)
            }

        assertEquals("role.view", refusal.permissionCode)
        // Neither the role lock nor the grant row was touched, and nothing was written.
        assertTrue(fixture.persistence.calls.isEmpty())
        assertTrue(fixture.persistence.removedPermissions.isEmpty())
        assertTrue(fixture.audits.events.isEmpty())
    }

    /** A grant row of another role, or none at all, is the same 404 once the caller is cleared. */
    @Test
    fun `removing a grant the role does not own is not found`() {
        fixture.persistence.roles[fixture.roleId] = fixture.tenantRole()
        fixture.persistence.permissions["tenant.approve"] = fixture.permissionId
        val foreign = uuidV7()
        fixture.persistence.grantRows[foreign] = uuidV7() to "tenant.approve"

        listOf(foreign, uuidV7()).forEach { rolePermissionId ->
            val missing =
                assertFailsWith<ResourceNotFoundException> {
                    fixture.service.removePermissionFromRole(
                        RemovePermissionFromRole(
                            fixture.organisationId,
                            fixture.roleId,
                            rolePermissionId,
                            fixture.actorId,
                        ),
                    )
                }
            assertEquals("Role permission not found", missing.safeDetail)
        }
        assertTrue(fixture.persistence.removedPermissions.isEmpty())
    }

    /** No grant at all: refused from the grants alone, before the assignment row is read. */
    @Test
    fun `revoking a role assignment is refused before the row is read without any grant`() {
        val target = fixture.branchRoleAssignment(fixture.branchId)
        doThrow(MissingPermissionException("user.revoke_role"))
            .`when`(fixture.permissionGuard)
            .mutationBranchVisibility(fixture.actorId, fixture.organisationId, "user.revoke_role")

        assertFailsWith<MissingPermissionException> {
            fixture.service.revokeRoleAssignment(fixture.revokeAssignment(target))
        }

        assertTrue(fixture.persistence.calls.isEmpty())
        assertEquals(0, fixture.persistence.revokeCalls)
    }

    /** Unknown, foreign-branch and tenant-scope rows give a branch-scoped caller one 403. */
    @Test
    fun `a branch scoped revoker gets the identical refusal for unknown foreign and tenant rows`() {
        val own = fixture.branchRoleAssignment(fixture.branchId)
        val foreign = fixture.branchRoleAssignment(uuidV7())
        val tenantRow = fixture.tenantRoleAssignment()
        fixture.visibleOnlyAt(fixture.branchId)

        val refusals =
            listOf(foreign, tenantRow, uuidV7()).map { assignmentId ->
                assertFailsWith<MissingPermissionException> {
                    fixture.service.revokeRoleAssignment(fixture.revokeAssignment(assignmentId))
                }
            }

        assertEquals(1, refusals.map { it.safeDetail }.toSet().size)
        assertEquals("Missing permission: user.revoke_role.", refusals.first().safeDetail)
        assertEquals(1, refusals.map { it.code }.toSet().size)
        assertEquals(0, fixture.persistence.revokeCalls)
        assertTrue(fixture.audits.events.isEmpty())

        fixture.persistence.activeAssignments += own
        fixture.service.revokeRoleAssignment(fixture.revokeAssignment(own))
        assertEquals(1, fixture.persistence.revokeCalls)
    }

    /** A tenant-wide holder keeps the 404 for an unknown id and may revoke either scope. */
    @Test
    fun `a tenant wide revoker gets not found for an unknown id and revokes either scope`() {
        val tenantRow = fixture.tenantRoleAssignment()
        val branchRow = fixture.branchRoleAssignment(uuidV7())
        fixture.visibleEverywhere()

        val missing =
            assertFailsWith<ResourceNotFoundException> {
                fixture.service.revokeRoleAssignment(fixture.revokeAssignment(uuidV7()))
            }
        assertEquals("resource_not_found", missing.code)
        assertEquals(0, fixture.persistence.revokeCalls)

        fixture.persistence.activeAssignments += tenantRow
        fixture.service.revokeRoleAssignment(fixture.revokeAssignment(tenantRow))
        fixture.service.revokeRoleAssignment(fixture.revokeAssignment(branchRow))
        assertEquals(2, fixture.persistence.revokeCalls)
        // The revocation itself re-checks the scope the row names, at that scope.
        verify(fixture.permissionGuard)
            .requireTenantPermission(fixture.actorId, fixture.organisationId, "user.revoke_role")
    }

    /** Builds deterministic dependencies for role service tests. */
    private class Fixture {
        val organisationId: UUID = uuidV7()
        val roleId: UUID = uuidV7()
        val userId: UUID = uuidV7()
        val branchId: UUID = uuidV7()
        val actorId: UUID = uuidV7()
        val membershipId: UUID = uuidV7()
        val permissionId: UUID = uuidV7()
        val clock: Clock = Clock.fixed(Instant.parse("2026-07-14T10:00:00Z"), ZoneOffset.UTC)
        val persistence = AdministrationFake()
        val assignmentId: UUID = persistence.assignmentId
        val events = EventCapture()
        val audits = AuditCapture()
        val logs = LogCapture()
        val cacheManager = ConcurrentMapCacheManager(EffectivePermissionResolver.CACHE_NAME)
        val permissionCache =
            requireNotNull(cacheManager.getCache(EffectivePermissionResolver.CACHE_NAME))
        val resolver = EffectivePermissionResolver(PermissionQueriesFake(), cacheManager)
        val invalidator = PermissionCacheInvalidator(cacheManager, resolver)
        val permissionGuard: PermissionGuard = mock(PermissionGuard::class.java)
        val service =
            RoleManagementService(
                persistence,
                AuditService(audits, clock),
                events,
                invalidator,
                permissionGuard,
                RoleCompositionGuard(persistence),
                TransitionExecutor(clock, logs, events),
            )

        fun createRole(
            roleCode: String = "OPS",
            roleName: String = "Operations",
            requestId: String? = null,
        ) = CreateTenantRole(organisationId, roleCode, roleName, null, actorId, requestId)

        fun updateRole(
            roleName: String? = "Updated",
            changesDescription: Boolean = false,
            description: String? = null,
            requestId: String? = null,
        ) = UpdateTenantRole(
            organisationId,
            roleId,
            roleName,
            changesDescription,
            description,
            actorId,
            requestId,
        )

        fun activateRole(requestId: String? = null) =
            ActivateRole(organisationId, roleId, actorId, requestId)

        fun deactivateRole(requestId: String? = null) =
            DeactivateRole(organisationId, roleId, actorId, requestId)

        fun archiveRole(requestId: String? = null) =
            ArchiveRole(organisationId, roleId, actorId, requestId)

        /** A command removing a registered grant row of [code] on the role. */
        fun removePermission(
            code: String = "tenant.approve",
            requestId: String? = null,
        ): RemovePermissionFromRole {
            val rolePermissionId = uuidV7()
            persistence.grantRows[rolePermissionId] = roleId to code
            return RemovePermissionFromRole(
                organisationId,
                roleId,
                rolePermissionId,
                actorId,
                requestId,
            )
        }

        fun assignPermission(requestId: String? = null) =
            AssignPermissionToRole(organisationId, roleId, "tenant.approve", actorId, requestId)

        fun assignRole(
            scopeType: RoleScopeType = RoleScopeType.TENANT,
            branchId: UUID? = null,
            requestId: String? = null,
        ) = AssignRoleToUser(
            organisationId,
            userId,
            roleId,
            scopeType,
            branchId,
            actorId,
            requestId,
        )

        fun revokeAssignment(assignmentId: UUID) =
            RevokeRoleAssignment(organisationId, assignmentId, actorId)

        fun branchRoleAssignment(onBranch: UUID): UUID =
            uuidV7().also {
                persistence.roleAssignmentRows[it] =
                    RoleAssignmentTarget(userId, roleId, RoleScopeType.BRANCH, onBranch)
            }

        fun tenantRoleAssignment(): UUID =
            uuidV7().also {
                persistence.roleAssignmentRows[it] =
                    RoleAssignmentTarget(userId, roleId, RoleScopeType.TENANT, null)
            }

        fun visibleOnlyAt(vararg branchIds: UUID) {
            whenever(permissionGuard.mutationBranchVisibility(actorId, organisationId, REVOKE_ROLE))
                .thenReturn(BranchVisibility.Branches(branchIds.toSet()))
        }

        fun visibleEverywhere() {
            whenever(permissionGuard.mutationBranchVisibility(actorId, organisationId, REVOKE_ROLE))
                .thenReturn(BranchVisibility.AllBranches)
        }

        fun revokeRole(scopeType: RoleScopeType = RoleScopeType.TENANT) =
            RevokeRoleFromUser(organisationId, userId, roleId, scopeType, null, actorId)

        fun tenantRole() = RoleSnapshot(roleId, "OPS", false, RoleStatus.ACTIVE, 0)

        fun systemRole() = RoleSnapshot(roleId, "SYSTEM", true, RoleStatus.ACTIVE, 0)

        fun activeMembership() = MembershipSnapshot(membershipId, MembershipStatus.ACTIVE, "STAFF")

        fun primePermissionCache(membershipId: UUID) {
            resolver.effectivePermissions(membershipId)
        }
    }

    private companion object {
        const val SELF_ASSIGN = "user.assign_self"
        const val REVOKE_ROLE = "user.revoke_role"
    }

    /** Captures published transition events. */
    private class EventCapture : TransitionEventPublisher {
        val events = mutableListOf<TransitionEvent>()

        override fun publish(event: TransitionEvent) {
            events += event
        }
    }

    /** Captures transition-log rows without a database. */
    private class LogCapture : TransitionLogRepository {
        val rows = mutableListOf<TransitionLog>()

        override fun save(log: TransitionLog) {
            rows += log
        }
    }

    /** Captures audit records without a database. */
    private class AuditCapture : AuditEventRepository {
        val events = mutableListOf<AuditEvent>()

        override fun save(event: AuditEvent) {
            events += event
        }
    }

    /** Supplies cache-resolution data used only to register a cache key. */
    private class PermissionQueriesFake : PermissionResolutionQueries {
        override fun membershipStatus(membershipId: UUID): MembershipStatus =
            MembershipStatus.ACTIVE

        override fun rolePermissionCodes(
            membershipId: UUID,
            branchId: UUID?,
        ): Set<String> = setOf("tenant.approve")

        override fun directPermissionEffects(membershipId: UUID) =
            emptyList<PermissionEffectAssignment>()

        override fun branchIdsGranting(
            membershipId: UUID,
            permissionCode: String,
        ): Set<UUID> = emptySet()

        override fun grantsByScope(membershipId: UUID): List<PermissionScope> = emptyList()

        override fun lockedBreakGlassGrant(
            membershipId: UUID,
            permissionCode: String,
        ) = false
    }

    /** In-memory port implementation that records role-administration side effects. */
    private class AdministrationFake : IamAdministrationPersistence {
        val roleCodes = mutableSetOf<Pair<UUID, String>>()
        val roles = mutableMapOf<UUID, RoleSnapshot>()
        val permissions = mutableMapOf<String, UUID>()
        val riskLevels = mutableMapOf<String, String>()
        val memberships = mutableMapOf<UUID, MembershipSnapshot>()
        val membershipsWithRole = mutableMapOf<UUID, List<UUID>>()
        val activeBranchAssignments = mutableSetOf<UUID>()
        val activeAssignments = mutableListOf<UUID>()
        val updatedRoles = mutableListOf<Pair<UUID, String?>>()
        val updatedRowVersions = mutableListOf<Long>()
        val updatedDescriptions = mutableListOf<Pair<Boolean, String?>>()
        val statusChanges = mutableListOf<Pair<UUID, RoleStatus>>()
        val statusRowVersions = mutableListOf<Long>()
        val grantedPermissions = mutableListOf<UUID>()
        val removedPermissions = mutableListOf<UUID>()
        val heldCodes = mutableSetOf<String>()
        val requirements = mutableMapOf<String, Set<String>>()
        val grantRows = mutableMapOf<UUID, Pair<UUID, String>>()
        val roleAssignmentRows = mutableMapOf<UUID, RoleAssignmentTarget>()
        val calls = mutableListOf<String>()
        val activeAssignmentCounts = mutableMapOf<UUID, Long>()
        val inactiveCodes = mutableSetOf<String>()
        val assignedScopes = mutableListOf<Pair<RoleScopeType, UUID?>>()
        val assignmentId: UUID = uuidV7()
        var currentOrganisationStatus: OrganisationStatus? = OrganisationStatus.ACTIVE
        var revokeCalls = 0

        override fun roleCodeExists(
            organisationId: UUID,
            roleCode: String,
        ) = (organisationId to roleCode) in roleCodes

        override fun findRole(
            organisationId: UUID,
            roleId: UUID,
        ): RoleSnapshot? = roles[roleId]

        override fun lockRole(
            organisationId: UUID,
            roleId: UUID,
        ): RoleSnapshot? {
            calls += "lock"
            return roles[roleId]
        }

        override fun activePermissionCodes(
            organisationId: UUID,
            roleId: UUID,
        ): Set<String> {
            calls += "held"
            return heldCodes.toSet()
        }

        override fun isActivePermission(permissionCode: String) = permissionCode !in inactiveCodes

        override fun requiredViewCodes(permissionCodes: Collection<String>) =
            requirements.filterKeys { it in permissionCodes }

        override fun createRole(
            organisationId: UUID,
            roleCode: String,
            roleName: String,
            description: String?,
            actorId: UUID,
        ): UUID = uuidV7().also { roleCodes += organisationId to roleCode }

        override fun updateRole(
            organisationId: UUID,
            roleId: UUID,
            roleName: String?,
            changesDescription: Boolean,
            description: String?,
            rowVersion: Long,
            actorId: UUID,
        ) {
            updatedRoles += roleId to roleName
            updatedRowVersions += rowVersion
            updatedDescriptions += changesDescription to description
        }

        override fun setRoleStatus(
            organisationId: UUID,
            roleId: UUID,
            status: RoleStatus,
            rowVersion: Long,
            actorId: UUID,
        ) {
            statusChanges += roleId to status
            statusRowVersions += rowVersion
        }

        override fun permissionIdByCode(permissionCode: String): UUID? = permissions[permissionCode]

        override fun permissionRiskLevel(permissionCode: String): String? =
            riskLevels[permissionCode]

        override fun grantPermission(
            organisationId: UUID,
            roleId: UUID,
            permissionId: UUID,
            actorId: UUID,
        ): Boolean {
            calls += "grant"
            grantedPermissions += permissionId
            return true
        }

        override fun grantedPermissionCode(
            organisationId: UUID,
            roleId: UUID,
            rolePermissionId: UUID,
        ): String? {
            calls += "grant-row"
            return grantRows[rolePermissionId]?.takeIf { it.first == roleId }?.second
        }

        override fun removePermission(
            organisationId: UUID,
            roleId: UUID,
            permissionId: UUID,
            actorId: UUID,
        ): Boolean {
            calls += "remove"
            removedPermissions += permissionId
            return true
        }

        override fun membership(
            organisationId: UUID,
            userId: UUID,
        ): MembershipSnapshot? = memberships[userId]

        override fun organisationStatus(organisationId: UUID): OrganisationStatus? =
            currentOrganisationStatus

        override fun hasActiveBranchAssignment(
            organisationId: UUID,
            userId: UUID,
            branchId: UUID,
        ) = branchId in activeBranchAssignments

        override fun findRoleAssignment(
            organisationId: UUID,
            assignmentId: UUID,
        ): RoleAssignmentTarget? {
            calls += "assignment-row"
            return roleAssignmentRows[assignmentId]
        }

        override fun activeRoleAssignment(
            organisationId: UUID,
            userId: UUID,
            roleId: UUID,
            scopeType: RoleScopeType,
            branchId: UUID?,
        ): UUID? = activeAssignments.firstOrNull()

        override fun assignRole(
            organisationId: UUID,
            userId: UUID,
            roleId: UUID,
            scopeType: RoleScopeType,
            branchId: UUID?,
            actorId: UUID,
        ): UUID {
            assignedScopes += scopeType to branchId
            return assignmentId
        }

        override fun revokeRole(
            organisationId: UUID,
            userId: UUID,
            roleId: UUID,
            scopeType: RoleScopeType,
            branchId: UUID?,
            actorId: UUID,
        ): Boolean {
            revokeCalls += 1
            return true
        }

        override fun countActiveAssignmentsForRole(
            organisationId: UUID,
            roleId: UUID,
        ): Long {
            calls += "count"
            return activeAssignmentCounts[roleId] ?: 0L
        }

        override fun membershipIdsWithRole(
            organisationId: UUID,
            roleId: UUID,
        ): List<UUID> = membershipsWithRole[roleId].orEmpty()
    }
}
