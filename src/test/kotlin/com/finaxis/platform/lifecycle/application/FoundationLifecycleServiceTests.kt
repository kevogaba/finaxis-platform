package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditEvent
import com.finaxis.platform.common.audit.AuditEventRepository
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.context.ActorContext
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.transitions.ExternalizedTransitionEvent
import com.finaxis.platform.common.transitions.InternalTransitionEvent
import com.finaxis.platform.common.transitions.TransitionEvent
import com.finaxis.platform.common.transitions.TransitionEventPublisher
import com.finaxis.platform.common.transitions.TransitionExecutor
import com.finaxis.platform.common.transitions.TransitionLog
import com.finaxis.platform.common.transitions.TransitionLogRepository
import com.finaxis.platform.lifecycle.domain.BranchLifecycleState
import com.finaxis.platform.lifecycle.domain.BranchLifecycleTransition
import com.finaxis.platform.lifecycle.domain.FoundationLifecycleDefinitions
import com.finaxis.platform.lifecycle.domain.LifecycleAggregate
import com.finaxis.platform.lifecycle.domain.MembershipLifecycleState
import com.finaxis.platform.lifecycle.domain.MembershipLifecycleTransition
import com.finaxis.platform.lifecycle.domain.OrganisationLifecycleState
import com.finaxis.platform.lifecycle.domain.OrganisationLifecycleTransition
import com.finaxis.platform.lifecycle.domain.UserLifecycleState
import com.finaxis.platform.lifecycle.domain.UserLifecycleTransition
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FoundationLifecycleServiceTests {
    private val clock = Clock.fixed(Instant.parse("2026-07-13T10:00:00Z"), ZoneOffset.UTC)
    private val persistence = FakeLifecyclePersistence()
    private val logs = CapturingTransitionLogs()
    private val audits = CapturingAudits()
    private val events = CapturingTransitionPublisher()
    private val service =
        FoundationLifecycleService(
            TransitionExecutor(clock, logs, events),
            persistence,
            persistence,
            persistence,
            AuditService(audits, clock),
        )
    private val firstLoginActivation =
        UserFirstLoginActivationService(
            service,
            persistence,
            persistence,
            AuditService(audits, clock),
        )

    @Test
    fun `organisation provisioning publishes an internal transition event`() {
        val organisationId = uuidV7()
        persistence.organisations[organisationId] =
            LifecycleAggregate(
                organisationId,
                OrganisationLifecycleState.PENDING_APPROVAL,
                ORGANISATION,
            )

        val result =
            service.transition(
                OrganisationTransitionCommand(
                    organisationId,
                    OrganisationLifecycleTransition.START_PROVISIONING,
                ),
            )

        assertEquals(OrganisationLifecycleState.PROVISIONING, result.aggregate.state)
        assertEquals("START_PROVISIONING", logs.items.single().transition)
        assertEquals("organisation.start_provisioning", audits.items.single().action)
        assertNull(audits.items.single().subjectUserId)
        val event = events.published.single() as InternalTransitionEvent
        assertEquals(ORGANISATION, event.aggregateType)
        assertEquals(organisationId.toString(), event.aggregateId)
        assertEquals(OrganisationLifecycleTransition.START_PROVISIONING.name, event.transition)
    }

    @Test
    fun `transition audit treats a context carrying the system actor id as system`() {
        val organisationId = uuidV7()
        persistence.organisations[organisationId] =
            LifecycleAggregate(
                organisationId,
                OrganisationLifecycleState.PENDING_APPROVAL,
                ORGANISATION,
            )

        RequestContexts.withActor(
            ActorContext(SystemActor.ID, "system", "system", null),
        ) {
            service.transition(
                OrganisationTransitionCommand(
                    organisationId,
                    OrganisationLifecycleTransition.START_PROVISIONING,
                ),
            )
        }

        assertEquals("SYSTEM", audits.items.single().actorType)
        assertEquals(SystemActor.ID.toString(), audits.items.single().actorId)
    }

    @Test
    fun `branch activation is rejected until its organisation is active or provisioning`() {
        val organisationId = uuidV7()
        val branchId = uuidV7()
        persistence.organisationStates[organisationId] = OrganisationLifecycleState.DRAFT
        persistence.branches[organisationId to branchId] =
            LifecycleAggregate(branchId, BranchLifecycleState.PENDING_APPROVAL, BRANCH)

        val exception =
            assertThrows<ConflictException> {
                service.transition(
                    BranchTransitionCommand(
                        organisationId,
                        branchId,
                        BranchLifecycleTransition.ACTIVATE,
                    ),
                )
            }

        assertEquals(
            "A branch can be activated only for an active or provisioning organisation.",
            exception.message,
        )
        assertEquals(
            BranchLifecycleState.PENDING_APPROVAL,
            persistence.branches.getValue(organisationId to branchId).state,
        )
        assertTrue(logs.items.isEmpty())
    }

    @Test
    fun `branch reactivation is rejected when its organisation is suspended`() {
        val organisationId = uuidV7()
        val branchId = uuidV7()
        persistence.organisationStates[organisationId] = OrganisationLifecycleState.SUSPENDED
        persistence.branches[organisationId to branchId] =
            LifecycleAggregate(branchId, BranchLifecycleState.SUSPENDED, BRANCH)

        val exception =
            assertThrows<ConflictException> {
                service.transition(
                    BranchTransitionCommand(
                        organisationId,
                        branchId,
                        BranchLifecycleTransition.REACTIVATE,
                    ),
                )
            }

        assertEquals(
            "A branch can be reactivated only for an active or provisioning organisation.",
            exception.message,
        )
        assertEquals(
            BranchLifecycleState.SUSPENDED,
            persistence.branches.getValue(organisationId to branchId).state,
        )
        assertTrue(logs.items.isEmpty())
    }

    @Test
    fun `branch close is rejected while an active child branch exists`() {
        val organisationId = uuidV7()
        val branchId = uuidV7()
        persistence.organisationStates[organisationId] = OrganisationLifecycleState.ACTIVE
        persistence.activeChildBranches = true
        persistence.branches[organisationId to branchId] =
            LifecycleAggregate(branchId, BranchLifecycleState.ACTIVE, BRANCH)

        val exception =
            assertThrows<ConflictException> {
                service.transition(
                    BranchTransitionCommand(
                        organisationId,
                        branchId,
                        BranchLifecycleTransition.CLOSE,
                    ),
                )
            }

        assertEquals(
            "Close or re-parent active child branches before closing this branch.",
            exception.message,
        )
    }

    @Test
    fun `membership activation requires active organisation user branch and role`() {
        val organisationId = uuidV7()
        val membershipId = uuidV7()
        val userId = uuidV7()
        persistence.organisationStates[organisationId] = OrganisationLifecycleState.ACTIVE
        persistence.membershipUsers[organisationId to membershipId] = userId
        persistence.memberships[organisationId to membershipId] =
            LifecycleAggregate(membershipId, MembershipLifecycleState.PENDING_APPROVAL, MEMBERSHIP)
        persistence.userStates[userId] = UserLifecycleState.ACTIVE

        assertThrows<ConflictException> {
            service.transition(
                MembershipTransitionCommand(
                    organisationId,
                    membershipId,
                    transition = MembershipLifecycleTransition.ACTIVATE,
                ),
            )
        }

        assertEquals(
            MembershipLifecycleState.PENDING_APPROVAL,
            persistence.memberships.getValue(organisationId to membershipId).state,
        )
        val audit = audits.items.single()
        assertEquals("membership.activate", audit.action)
        assertEquals(com.finaxis.platform.common.audit.AuditOutcome.DENIED, audit.outcome)
        assertEquals("TransitionGuardException", audit.reason)
        assertEquals("N/A", audit.metadata["to"])
        assertEquals("PENDING_APPROVAL", audit.metadata["from"])
        assertEquals(userId.toString(), audit.subjectUserId)
    }

    @Test
    fun `a transition from the wrong source state is audited and rejected as a conflict`() {
        val organisationId = uuidV7()
        val membershipId = uuidV7()
        val userId = uuidV7()
        persistence.membershipUsers[organisationId to membershipId] = userId
        persistence.memberships[organisationId to membershipId] =
            LifecycleAggregate(membershipId, MembershipLifecycleState.ACTIVE, MEMBERSHIP)

        assertThrows<ConflictException> {
            service.transition(
                MembershipTransitionCommand(
                    organisationId,
                    membershipId,
                    transition = MembershipLifecycleTransition.ACTIVATE,
                ),
            )
        }

        val audit = audits.items.single()
        assertEquals(com.finaxis.platform.common.audit.AuditOutcome.FAILURE, audit.outcome)
        assertEquals("N/A", audit.metadata["to"])
        assertEquals("ACTIVE", audit.metadata["from"])
        assertEquals(userId.toString(), audit.subjectUserId)
    }

    @Test
    fun `a transition on an unknown organisation is a not found, not a server fault`() {
        assertThrows<ResourceNotFoundException> {
            service.transition(
                OrganisationTransitionCommand(uuidV7(), OrganisationLifecycleTransition.SUSPEND),
            )
        }
        assertTrue(logs.items.isEmpty())
    }

    @Test
    fun `a transition on an unknown branch is a not found, not a server fault`() {
        assertThrows<ResourceNotFoundException> {
            service.transition(
                BranchTransitionCommand(uuidV7(), uuidV7(), BranchLifecycleTransition.SUSPEND),
            )
        }
        assertTrue(logs.items.isEmpty())
    }

    @Test
    fun `a transition on an unknown user is a not found, not a server fault`() {
        assertThrows<ResourceNotFoundException> {
            service.transition(
                UserTransitionCommand(
                    uuidV7(),
                    uuidV7(),
                    transition = UserLifecycleTransition.SUSPEND,
                ),
            )
        }
        assertTrue(logs.items.isEmpty())
    }

    @Test
    fun `a transition on an unknown membership is a not found, not a server fault`() {
        assertThrows<ResourceNotFoundException> {
            service.transition(
                MembershipTransitionCommand(
                    uuidV7(),
                    uuidV7(),
                    transition = MembershipLifecycleTransition.SUSPEND,
                ),
            )
        }
        assertTrue(logs.items.isEmpty())
    }

    @Test
    fun `membership activation publishes its externalized event with resolved user metadata`() {
        val organisationId = uuidV7()
        val userId = uuidV7()
        val membershipId = uuidV7()
        val branchId = uuidV7()
        persistence.organisationStates[organisationId] = OrganisationLifecycleState.ACTIVE
        persistence.membershipUsers[organisationId to membershipId] = userId
        persistence.memberships[organisationId to membershipId] =
            LifecycleAggregate(membershipId, MembershipLifecycleState.PENDING_APPROVAL, MEMBERSHIP)
        persistence.userStates[userId] = UserLifecycleState.ACTIVE
        persistence.branchAssignments = true
        persistence.roleAssignments = true

        service.transition(
            MembershipTransitionCommand(
                organisationId,
                membershipId,
                branchId = branchId,
                transition = MembershipLifecycleTransition.ACTIVATE,
            ),
        )

        assertEquals(
            userId.toString(),
            audits.items.single { it.action == "membership.activate" }.subjectUserId,
        )
        val event = events.published.single() as ExternalizedTransitionEvent
        assertEquals("finaxis.lifecycle.membership.activated", event.target)
        assertEquals(MEMBERSHIP, event.aggregateType)
        assertEquals(membershipId.toString(), event.aggregateId)
        assertEquals(MembershipLifecycleTransition.ACTIVATE.name, event.transition)
        assertEquals(
            mapOf(
                "membershipId" to membershipId.toString(),
                "userId" to userId.toString(),
                "organisationId" to organisationId.toString(),
                "branchId" to branchId.toString(),
                "occurredAt" to clock.instant().toString(),
            ),
            event.metadata,
        )
    }

    @Test
    fun `completed user deactivation does not mutate assignment aggregates`() {
        // Assignment revocation on deactivation is owned by UserProvisioningService, not the
        // generic FSM transition; see UserProvisioningServiceTests for that behaviour.
        val organisationId = uuidV7()
        val userId = uuidV7()
        persistence.users[userId] =
            LifecycleAggregate(
                userId,
                UserLifecycleState.DEACTIVATING,
                USER_ACCOUNT,
            )

        service.transition(
            UserTransitionCommand(
                organisationId,
                userId,
                transition = UserLifecycleTransition.COMPLETE_DEACTIVATION,
            ),
        )

        assertTrue(persistence.revokedUsers.isEmpty())
        assertFalse(audits.items.isEmpty())
        assertEquals(
            userId.toString(),
            audits.items.single { it.action == "user_account.complete_deactivation" }.subjectUserId,
        )
        assertEquals(
            "DEACTIVATED",
            persistence.users
                .getValue(userId)
                .state.name,
        )
    }

    @Test
    fun `first login activation transitions invited user and updates last login`() {
        val organisationId = uuidV7()
        val userId = uuidV7()
        persistence.users[userId] =
            LifecycleAggregate(
                userId,
                UserLifecycleState.INVITED,
                USER_ACCOUNT,
            )

        firstLoginActivation.activateOnFirstLogin(userId, organisationId)

        assertEquals(UserLifecycleState.ACTIVE, persistence.users.getValue(userId).state)
        assertEquals(listOf(userId), persistence.lastLoginUsers)
        assertTrue(audits.items.any { event -> event.action == "user.first_login_activation" })
        assertEquals(
            listOf(userId.toString(), userId.toString()),
            audits.items.map { it.subjectUserId },
        )
    }

    @Test
    fun `first login activation only updates last login for active user`() {
        val organisationId = uuidV7()
        val userId = uuidV7()
        persistence.users[userId] =
            LifecycleAggregate(
                userId,
                UserLifecycleState.ACTIVE,
                USER_ACCOUNT,
            )

        firstLoginActivation.activateOnFirstLogin(userId, organisationId)

        assertEquals(UserLifecycleState.ACTIVE, persistence.users.getValue(userId).state)
        assertEquals(listOf(userId), persistence.lastLoginUsers)
        assertTrue(logs.items.isEmpty())
        assertTrue(audits.items.isEmpty())
    }

    @Test
    fun `no declared transition can move the platform organisation`() {
        // Whatever the caller, whichever edge: the engine itself refuses the reserved PLATFORM
        // organisation (issue #205), so a future caller that skips OrganisationProvisioningService
        // still cannot suspend, deprovision or archive it.
        val platformId = PlatformOrganisation.ID
        val definitions = FoundationLifecycleDefinitions.organisationGraph().definitions()
        assertEquals(OrganisationLifecycleTransition.entries.size, definitions.size)

        definitions.forEach { definition ->
            persistence.organisations[platformId] =
                LifecycleAggregate(platformId, definition.from, ORGANISATION)

            val failure =
                assertThrows<ConflictException>(definition.transition.name) {
                    service.transition(
                        OrganisationTransitionCommand(platformId, definition.transition),
                    )
                }

            assertEquals(PLATFORM_PROTECTED_DETAIL, failure.safeDetail, definition.transition.name)
            assertEquals(
                definition.from,
                persistence.organisations.getValue(platformId).state,
                definition.transition.name,
            )
        }
        assertTrue(logs.items.isEmpty())
        assertTrue(events.published.isEmpty())
        // Each refusal is audited as DENIED in its own transaction, so a probe leaves a trail.
        assertEquals(definitions.size, audits.items.size)
        assertTrue(audits.items.all { it.outcome == AuditOutcome.DENIED })
    }

    @Test
    fun `the platform organisation guard does not restrict other tenants`() {
        val organisationId = uuidV7()
        persistence.organisations[organisationId] =
            LifecycleAggregate(organisationId, OrganisationLifecycleState.ACTIVE, ORGANISATION)

        service.transition(
            OrganisationTransitionCommand(organisationId, OrganisationLifecycleTransition.SUSPEND),
        )

        assertEquals(
            OrganisationLifecycleState.SUSPENDED,
            persistence.organisations.getValue(organisationId).state,
        )
    }

    @Test
    fun `platform branches and memberships still transition`() {
        // Only the organisation aggregate is protected: platform memberships and branches move
        // through their own lifecycles (the platform user routes), and that must keep working.
        val platformId = PlatformOrganisation.ID
        val branchId = uuidV7()
        persistence.organisationStates[platformId] = OrganisationLifecycleState.ACTIVE
        persistence.branches[platformId to branchId] =
            LifecycleAggregate(branchId, BranchLifecycleState.ACTIVE, BRANCH)

        service.transition(
            BranchTransitionCommand(platformId, branchId, BranchLifecycleTransition.SUSPEND),
        )

        assertEquals(
            BranchLifecycleState.SUSPENDED,
            persistence.branches.getValue(platformId to branchId).state,
        )
    }
}

private class FakeLifecyclePersistence :
    FoundationLifecycleReader,
    FoundationLifecycleWriter,
    FirstLoginActivationStore,
    com.finaxis.platform.lifecycle.domain.LifecyclePrerequisites {
    override fun findBranchIdsWithin(
        organisationId: UUID,
        branchIds: Set<UUID>,
    ): Set<UUID> = branchIds.filterTo(HashSet()) { findBranch(organisationId, it) != null }

    override fun findBranchIdsByCode(
        organisationId: UUID,
        codes: Set<String>,
    ): Map<String, UUID> = emptyMap()

    val organisations = mutableMapOf<UUID, LifecycleAggregate<OrganisationLifecycleState>>()
    val branches = mutableMapOf<Pair<UUID, UUID>, LifecycleAggregate<BranchLifecycleState>>()
    val users = mutableMapOf<UUID, LifecycleAggregate<UserLifecycleState>>()
    val memberships = mutableMapOf<Pair<UUID, UUID>, LifecycleAggregate<MembershipLifecycleState>>()
    val organisationStates = mutableMapOf<UUID, OrganisationLifecycleState>()
    val userStates = mutableMapOf<UUID, UserLifecycleState>()
    val membershipUsers = mutableMapOf<Pair<UUID, UUID>, UUID>()
    val revokedUsers = mutableSetOf<Pair<UUID, UUID>>()
    val lastLoginUsers = mutableListOf<UUID>()
    var branchAssignments = false
    var roleAssignments = false
    var activeChildBranches = false

    override fun findOrganisation(id: UUID) = organisations[id]

    override fun findBranch(
        organisationId: UUID,
        branchId: UUID,
    ) = branches[organisationId to branchId]

    override fun findUser(userId: UUID) = users[userId]

    override fun findMembership(
        organisationId: UUID,
        membershipId: UUID,
    ) = memberships[organisationId to membershipId]

    override fun membershipUserId(
        organisationId: UUID,
        membershipId: UUID,
    ) = membershipUsers[organisationId to membershipId]

    override fun findOrganisationIdsForActiveUserAccess(userId: UUID): Set<UUID> = emptySet()

    override fun saveOrganisation(aggregate: LifecycleAggregate<OrganisationLifecycleState>) =
        aggregate

    override fun saveBranch(aggregate: LifecycleAggregate<BranchLifecycleState>) = aggregate

    override fun saveUser(aggregate: LifecycleAggregate<UserLifecycleState>) = aggregate

    override fun saveMembership(aggregate: LifecycleAggregate<MembershipLifecycleState>) = aggregate

    override fun revokeActiveAssignments(
        organisationId: UUID,
        userId: UUID,
    ): List<DeprovisionedAssignment> {
        revokedUsers.add(organisationId to userId)
        return emptyList()
    }

    override fun updateLastLoginAt(userId: UUID) {
        lastLoginUsers.add(userId)
    }

    override fun organisationState(organisationId: UUID) = organisationStates[organisationId]

    override fun branchHasActiveAssignments(
        organisationId: UUID,
        branchId: UUID,
    ) = false

    override fun branchHasActiveChildren(
        organisationId: UUID,
        branchId: UUID,
    ) = activeChildBranches

    override fun userHasKeycloakIdentity(userId: UUID) = true

    override fun userState(userId: UUID) = userStates[userId]

    override fun membershipIsBranchExempt(
        organisationId: UUID,
        userId: UUID,
    ) = false

    override fun membershipHasActiveBranchAssignment(
        organisationId: UUID,
        userId: UUID,
    ) = branchAssignments

    override fun membershipHasActiveRoleAssignment(
        organisationId: UUID,
        userId: UUID,
    ) = roleAssignments
}

private class CapturingTransitionLogs : TransitionLogRepository {
    val items = mutableListOf<TransitionLog>()

    override fun save(log: TransitionLog) {
        items.add(log)
    }
}

private class CapturingAudits : AuditEventRepository {
    val items = mutableListOf<AuditEvent>()

    override fun save(event: AuditEvent) {
        items.add(event)
    }
}

private class CapturingTransitionPublisher : TransitionEventPublisher {
    val published = mutableListOf<TransitionEvent>()

    override fun publish(event: TransitionEvent) {
        published.add(event)
    }
}

private const val PLATFORM_PROTECTED_DETAIL =
    "The platform organisation cannot be suspended, deprovisioned or otherwise changed " +
        "through the tenant lifecycle."
private const val ORGANISATION = "ORGANISATION"
private const val BRANCH = "BRANCH"
private const val MEMBERSHIP = "MEMBERSHIP"
private const val USER_ACCOUNT = "USER_ACCOUNT"
