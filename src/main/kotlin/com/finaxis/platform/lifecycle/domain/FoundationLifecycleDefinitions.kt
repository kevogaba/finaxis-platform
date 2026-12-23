package com.finaxis.platform.lifecycle.domain

import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.transitions.TransitionCommand
import com.finaxis.platform.common.transitions.TransitionDefinition
import com.finaxis.platform.common.transitions.TransitionEventFactory
import com.finaxis.platform.common.transitions.TransitionGraph
import com.finaxis.platform.common.transitions.TransitionGuard
import com.finaxis.platform.common.transitions.TransitionGuardException
import com.finaxis.platform.common.transitions.Transitionable
import java.util.UUID

/** Lifecycle states for an organisation. */
enum class OrganisationLifecycleState {
    DRAFT,
    PENDING_APPROVAL,
    PROVISIONING,
    ACTIVE,
    SUSPENDED,
    DEPROVISIONING,
    DEPROVISIONED,
    REJECTED,
    ARCHIVED,
}

/** Explicit transitions permitted for an organisation. */
enum class OrganisationLifecycleTransition {
    SUBMIT,
    START_PROVISIONING,
    ACTIVATE,
    REJECT,
    RETURN_FOR_CHANGES,
    SUSPEND,
    REACTIVATE,
    START_DEPROVISIONING,
    START_SUSPENDED_DEPROVISIONING,
    COMPLETE_DEPROVISIONING,
    ARCHIVE,
}

/** Lifecycle states for a branch. */
enum class BranchLifecycleState {
    DRAFT,
    PENDING_APPROVAL,
    ACTIVE,
    SUSPENDED,
    CLOSED,
    ARCHIVED,
}

/** Explicit transitions permitted for a branch. */
enum class BranchLifecycleTransition {
    SUBMIT,
    ACTIVATE,
    RETURN_FOR_CHANGES,
    SUSPEND,
    SUSPEND_DRAFT,
    SUSPEND_PENDING_APPROVAL,
    CONFIRM_SUSPENDED,
    REACTIVATE,
    CLOSE,
    CLOSE_SUSPENDED,
    DISCARD,
    ARCHIVE,
}

/** Lifecycle states for a global application user. */
enum class UserLifecycleState {
    DRAFT,
    PENDING_APPROVAL,
    PROVISIONING_IDP,
    INVITED,
    ACTIVE,
    SUSPENDED,
    LOCKED,
    DEACTIVATING,
    DEACTIVATED,
    ARCHIVED,
}

/** Explicit transitions permitted for a global application user. */
enum class UserLifecycleTransition {
    SUBMIT,
    START_IDP_PROVISIONING,
    INVITE,
    ACTIVATE,
    SUSPEND,
    REACTIVATE,
    LOCK,
    UNLOCK,
    START_DEACTIVATION,
    COMPLETE_DEACTIVATION,
    ARCHIVE,
}

/** Lifecycle states for an organisation membership. */
enum class MembershipLifecycleState {
    PENDING_APPROVAL,
    ACTIVE,
    SUSPENDED,
    REVOKED,
}

/** Explicit transitions permitted for an organisation membership. */
enum class MembershipLifecycleTransition {
    ACTIVATE,
    SUSPEND,
    REACTIVATE,
    REVOKE,
    REVOKE_PENDING,
    REVOKE_SUSPENDED,

    /** A revoked member invited again: the membership row is reused and awaits a new checker. */
    REINVITE,
}

/** Mutable transition target owned by the lifecycle application service. */
class LifecycleAggregate<S : Enum<S>>(
    id: UUID,
    override var state: S,
    override val aggregateType: String,
    /** Owning organisation for tenant-scoped aggregates; null for global aggregates like users. */
    val organisationId: UUID? = null,
    /** Row version read alongside [state]; the save must fail if it no longer matches. */
    val rowVersion: Long? = null,
) : Transitionable<S> {
    override val aggregateId: String = id.toString()

    /** Reason attached to the status currently being persisted, when the command supplied one. */
    var transitionReason: String? = null

    override fun transitionTo(state: S) {
        this.state = state
    }
}

/** Read-only facts required by deterministic lifecycle guards. */
interface LifecyclePrerequisites {
    /** Looks up the current lifecycle state of an organisation. */
    fun organisationState(organisationId: UUID): OrganisationLifecycleState?

    /** Returns whether an active branch assignment would prevent a branch closure. */
    fun branchHasActiveAssignments(
        organisationId: UUID,
        branchId: UUID,
    ): Boolean

    /** Returns whether an active child branch prevents closure of its parent. */
    fun branchHasActiveChildren(
        organisationId: UUID,
        branchId: UUID,
    ): Boolean

    /** Returns whether the user has an active Keycloak identity link. */
    fun userHasKeycloakIdentity(userId: UUID): Boolean

    /** Looks up the current lifecycle state of a global application user. */
    fun userState(userId: UUID): UserLifecycleState?

    /** Returns whether the membership's type exempts it from requiring a branch assignment. */
    fun membershipIsBranchExempt(
        organisationId: UUID,
        userId: UUID,
    ): Boolean

    /** Returns whether the membership grants at least one active branch assignment. */
    fun membershipHasActiveBranchAssignment(
        organisationId: UUID,
        userId: UUID,
    ): Boolean

    /** Returns whether the membership grants at least one active role assignment. */
    fun membershipHasActiveRoleAssignment(
        organisationId: UUID,
        userId: UUID,
    ): Boolean
}

/** Foundation graphs. Legal directions are explicit and independent of UI or role names. */
object FoundationLifecycleDefinitions {
    /**
     * The safe detail of the refusal to transition the reserved `PLATFORM` organisation. Public
     * so the application layer's own refusal (`OrganisationProvisioningService`) says exactly the
     * same thing as this graph's guard.
     */
    const val PLATFORM_ORGANISATION_PROTECTED_DETAIL =
        "The platform organisation cannot be suspended, deprovisioned or otherwise changed " +
            "through the tenant lifecycle."

    /**
     * Defines the complete explicit organisation lifecycle graph.
     *
     * Every edge carries `PLATFORM_ORGANISATION_GUARD`: the reserved `PLATFORM` organisation is the
     * identity every platform principal authenticates against, so no transition, from any state,
     * may move it (issue #205). It is enforced here, in the engine, and not only in
     * `OrganisationProvisioningService`, so a future caller of `FoundationLifecycleService` cannot
     * route around it; `V20` adds the same line in the database.
     */
    fun organisationGraph(): OrganisationGraph =
        TransitionGraph(
            (organisationProvisioningDefinitions() + organisationDeprovisioningDefinitions())
                .map { it.copy(guards = it.guards + PLATFORM_ORGANISATION_GUARD) },
        )

    private fun organisationProvisioningDefinitions(): List<
        TransitionDefinition<
            OrganisationLifecycleState,
            OrganisationLifecycleTransition,
            LifecycleAggregate<OrganisationLifecycleState>,
        >,
    > =
        listOf(
            definition(
                OrganisationLifecycleTransition.SUBMIT,
                OrganisationLifecycleState.DRAFT,
                OrganisationLifecycleState.PENDING_APPROVAL,
            ),
            definition(
                OrganisationLifecycleTransition.START_PROVISIONING,
                OrganisationLifecycleState.PENDING_APPROVAL,
                OrganisationLifecycleState.PROVISIONING,
            ),
            definition(
                OrganisationLifecycleTransition.ACTIVATE,
                OrganisationLifecycleState.PROVISIONING,
                OrganisationLifecycleState.ACTIVE,
                listOf(
                    TransitionEventFactory { context ->
                        OrganisationActivated(UUID.fromString(context.aggregate.aggregateId))
                    },
                ),
            ),
            definition(
                OrganisationLifecycleTransition.REJECT,
                OrganisationLifecycleState.PENDING_APPROVAL,
                OrganisationLifecycleState.REJECTED,
            ),
            // The checker's recoverable decision (ADR 0029, 3c): the maker amends the draft and
            // resubmits it through the unchanged SUBMIT. REJECT stays terminal.
            definition(
                OrganisationLifecycleTransition.RETURN_FOR_CHANGES,
                OrganisationLifecycleState.PENDING_APPROVAL,
                OrganisationLifecycleState.DRAFT,
            ),
            definition(
                OrganisationLifecycleTransition.SUSPEND,
                OrganisationLifecycleState.ACTIVE,
                OrganisationLifecycleState.SUSPENDED,
            ),
            definition(
                OrganisationLifecycleTransition.REACTIVATE,
                OrganisationLifecycleState.SUSPENDED,
                OrganisationLifecycleState.ACTIVE,
            ),
        )

    private fun organisationDeprovisioningDefinitions(): List<
        TransitionDefinition<
            OrganisationLifecycleState,
            OrganisationLifecycleTransition,
            LifecycleAggregate<OrganisationLifecycleState>,
        >,
    > =
        listOf(
            definition(
                OrganisationLifecycleTransition.START_DEPROVISIONING,
                OrganisationLifecycleState.ACTIVE,
                OrganisationLifecycleState.DEPROVISIONING,
            ),
            definition(
                OrganisationLifecycleTransition.START_SUSPENDED_DEPROVISIONING,
                OrganisationLifecycleState.SUSPENDED,
                OrganisationLifecycleState.DEPROVISIONING,
            ),
            definition(
                OrganisationLifecycleTransition.COMPLETE_DEPROVISIONING,
                OrganisationLifecycleState.DEPROVISIONING,
                OrganisationLifecycleState.DEPROVISIONED,
            ),
            definition(
                OrganisationLifecycleTransition.ARCHIVE,
                OrganisationLifecycleState.DEPROVISIONED,
                OrganisationLifecycleState.ARCHIVED,
            ),
        )

    /** Defines the branch lifecycle graph and its organisation/assignment guards. */
    fun branchGraph(
        prerequisites: LifecyclePrerequisites,
        organisationId: UUID,
        branchId: UUID,
    ): BranchGraph =
        TransitionGraph(
            BranchDefinitions.approval(prerequisites, organisationId) +
                BranchDefinitions.operational(prerequisites, organisationId) +
                BranchDefinitions.closing(prerequisites, organisationId, branchId),
        )

    private object BranchDefinitions {
        fun approval(
            prerequisites: LifecyclePrerequisites,
            organisationId: UUID,
        ): List<
            TransitionDefinition<
                BranchLifecycleState,
                BranchLifecycleTransition,
                LifecycleAggregate<BranchLifecycleState>,
            >,
        > =
            listOf(
                definition(
                    BranchLifecycleTransition.SUBMIT,
                    BranchLifecycleState.DRAFT,
                    BranchLifecycleState.PENDING_APPROVAL,
                ),
                definition(
                    BranchLifecycleTransition.ACTIVATE,
                    BranchLifecycleState.PENDING_APPROVAL,
                    BranchLifecycleState.ACTIVE,
                    guards =
                        listOf(
                            branchActivationGuard(prerequisites, organisationId),
                        ),
                ),
                // One edge serves the checker's return and the maker's withdrawal (ADR 0029): the
                // service tells them apart by actor.
                definition(
                    BranchLifecycleTransition.RETURN_FOR_CHANGES,
                    BranchLifecycleState.PENDING_APPROVAL,
                    BranchLifecycleState.DRAFT,
                ),
            )

        fun operational(
            prerequisites: LifecyclePrerequisites,
            organisationId: UUID,
        ): List<
            TransitionDefinition<
                BranchLifecycleState,
                BranchLifecycleTransition,
                LifecycleAggregate<BranchLifecycleState>,
            >,
        > =
            listOf(
                definition(
                    BranchLifecycleTransition.SUSPEND,
                    BranchLifecycleState.ACTIVE,
                    BranchLifecycleState.SUSPENDED,
                ),
                definition(
                    BranchLifecycleTransition.SUSPEND_DRAFT,
                    BranchLifecycleState.DRAFT,
                    BranchLifecycleState.SUSPENDED,
                ),
                definition(
                    BranchLifecycleTransition.SUSPEND_PENDING_APPROVAL,
                    BranchLifecycleState.PENDING_APPROVAL,
                    BranchLifecycleState.SUSPENDED,
                ),
                definition(
                    BranchLifecycleTransition.CONFIRM_SUSPENDED,
                    BranchLifecycleState.SUSPENDED,
                    BranchLifecycleState.SUSPENDED,
                ),
                definition(
                    BranchLifecycleTransition.REACTIVATE,
                    BranchLifecycleState.SUSPENDED,
                    BranchLifecycleState.ACTIVE,
                    guards =
                        listOf(
                            branchActivationGuard(prerequisites, organisationId, "reactivated"),
                        ),
                ),
            )

        /** The ways out of a branch's life: closing, discarding a draft, and archiving. */
        fun closing(
            prerequisites: LifecyclePrerequisites,
            organisationId: UUID,
            branchId: UUID,
        ): List<
            TransitionDefinition<
                BranchLifecycleState,
                BranchLifecycleTransition,
                LifecycleAggregate<BranchLifecycleState>,
            >,
        > =
            listOf(
                definition(
                    BranchLifecycleTransition.CLOSE,
                    BranchLifecycleState.ACTIVE,
                    BranchLifecycleState.CLOSED,
                    guards =
                        listOf(
                            branchClosureGuard(prerequisites, organisationId, branchId),
                        ),
                ),
                definition(
                    BranchLifecycleTransition.CLOSE_SUSPENDED,
                    BranchLifecycleState.SUSPENDED,
                    BranchLifecycleState.CLOSED,
                    guards = listOf(branchClosureGuard(prerequisites, organisationId, branchId)),
                ),
                // A draft that is abandoned (ADR 0036): the direct way to the CLOSED state that
                // SUSPEND_DRAFT then CLOSE_SUSPENDED reaches by way of a tenant deprovisioning.
                definition(
                    BranchLifecycleTransition.DISCARD,
                    BranchLifecycleState.DRAFT,
                    BranchLifecycleState.CLOSED,
                    guards =
                        listOf(
                            branchClosureGuard(
                                prerequisites,
                                organisationId,
                                branchId,
                                "discarding",
                            ),
                        ),
                ),
                definition(
                    BranchLifecycleTransition.ARCHIVE,
                    BranchLifecycleState.CLOSED,
                    BranchLifecycleState.ARCHIVED,
                ),
            )
    }

    /** Defines the user lifecycle graph and its Keycloak-link guard. */
    fun userGraph(
        prerequisites: LifecyclePrerequisites,
        userId: UUID,
    ): UserGraph =
        TransitionGraph(
            userProvisioningDefinitions(prerequisites, userId) +
                listOf(
                    definition(
                        UserLifecycleTransition.LOCK,
                        UserLifecycleState.ACTIVE,
                        UserLifecycleState.LOCKED,
                    ),
                    definition(
                        UserLifecycleTransition.UNLOCK,
                        UserLifecycleState.LOCKED,
                        UserLifecycleState.ACTIVE,
                    ),
                    definition(
                        UserLifecycleTransition.START_DEACTIVATION,
                        UserLifecycleState.ACTIVE,
                        UserLifecycleState.DEACTIVATING,
                    ),
                    definition(
                        UserLifecycleTransition.COMPLETE_DEACTIVATION,
                        UserLifecycleState.DEACTIVATING,
                        UserLifecycleState.DEACTIVATED,
                    ),
                    definition(
                        UserLifecycleTransition.ARCHIVE,
                        UserLifecycleState.DEACTIVATED,
                        UserLifecycleState.ARCHIVED,
                    ),
                ),
        )

    /** Defines the membership lifecycle graph and its access-readiness guards. */
    fun membershipGraph(
        prerequisites: LifecyclePrerequisites,
        organisationId: UUID,
        userId: UUID,
    ): MembershipGraph =
        TransitionGraph(
            listOf(
                definition(
                    MembershipLifecycleTransition.ACTIVATE,
                    MembershipLifecycleState.PENDING_APPROVAL,
                    MembershipLifecycleState.ACTIVE,
                    listOf(membershipActivationEventFactory()),
                    membershipActivationGuards(prerequisites, organisationId, userId),
                ),
                definition(
                    MembershipLifecycleTransition.SUSPEND,
                    MembershipLifecycleState.ACTIVE,
                    MembershipLifecycleState.SUSPENDED,
                ),
                definition(
                    MembershipLifecycleTransition.REACTIVATE,
                    MembershipLifecycleState.SUSPENDED,
                    MembershipLifecycleState.ACTIVE,
                ),
                definition(
                    MembershipLifecycleTransition.REVOKE,
                    MembershipLifecycleState.ACTIVE,
                    MembershipLifecycleState.REVOKED,
                ),
                definition(
                    MembershipLifecycleTransition.REVOKE_PENDING,
                    MembershipLifecycleState.PENDING_APPROVAL,
                    MembershipLifecycleState.REVOKED,
                ),
                definition(
                    MembershipLifecycleTransition.REVOKE_SUSPENDED,
                    MembershipLifecycleState.SUSPENDED,
                    MembershipLifecycleState.REVOKED,
                ),
                // The one way out of REVOKED (ADR 0037): the invite route reuses the revoked row
                // instead of refusing the returning person, and a checker must approve it again.
                // The event stays in the process: nobody is told until the approval.
                definition(
                    MembershipLifecycleTransition.REINVITE,
                    MembershipLifecycleState.REVOKED,
                    MembershipLifecycleState.PENDING_APPROVAL,
                    listOf(
                        TransitionEventFactory { context ->
                            MembershipReinvited(UUID.fromString(context.aggregate.aggregateId))
                        },
                    ),
                ),
            ),
        )

    private fun <S : Enum<S>, T : Enum<T>> definition(
        transition: T,
        from: S,
        to: S,
        eventFactories: List<TransitionEventFactory<S, T, LifecycleAggregate<S>>> = emptyList(),
        guards: List<TransitionGuard<S, T, LifecycleAggregate<S>>> = emptyList(),
    ): TransitionDefinition<S, T, LifecycleAggregate<S>> =
        TransitionDefinition(transition, from, to, guards = guards, eventFactories = eventFactories)
}

private fun membershipActivationEventFactory(): TransitionEventFactory<
    MembershipLifecycleState,
    MembershipLifecycleTransition,
    LifecycleAggregate<MembershipLifecycleState>,
> =
    TransitionEventFactory { context ->
        MembershipActivated(
            organisationId = context.command.requiredId(ORGANISATION_ID),
            membershipId = UUID.fromString(context.aggregate.aggregateId),
            userId = context.command.requiredId(USER_ID),
            occurredAt = context.occurredAt,
        )
    }

private fun TransitionCommand.requiredId(field: String): UUID =
    UUID.fromString(requireNotNull(metadata[field]) { "Missing $field." }.toString())

private const val USER_ID = "userId"
private const val ORGANISATION_ID = "organisationId"

private fun userProvisioningDefinitions(
    prerequisites: LifecyclePrerequisites,
    userId: UUID,
): List<
    TransitionDefinition<
        UserLifecycleState,
        UserLifecycleTransition,
        LifecycleAggregate<UserLifecycleState>,
    >,
> =
    listOf(
        TransitionDefinition(
            transition = UserLifecycleTransition.SUBMIT,
            from = UserLifecycleState.DRAFT,
            to = UserLifecycleState.PENDING_APPROVAL,
        ),
        userDefinition(
            UserLifecycleTransition.START_IDP_PROVISIONING,
            UserLifecycleState.PENDING_APPROVAL,
            UserLifecycleState.PROVISIONING_IDP,
        ),
        userDefinition(
            UserLifecycleTransition.INVITE,
            UserLifecycleState.PROVISIONING_IDP,
            UserLifecycleState.INVITED,
        ),
        userDefinition(
            UserLifecycleTransition.ACTIVATE,
            UserLifecycleState.INVITED,
            UserLifecycleState.ACTIVE,
            guards = listOf(userIdentityGuard(prerequisites, userId)),
        ),
        userDefinition(
            UserLifecycleTransition.SUSPEND,
            UserLifecycleState.ACTIVE,
            UserLifecycleState.SUSPENDED,
        ),
        userDefinition(
            UserLifecycleTransition.REACTIVATE,
            UserLifecycleState.SUSPENDED,
            UserLifecycleState.ACTIVE,
            guards = listOf(userIdentityGuard(prerequisites, userId)),
        ),
    )

private fun membershipActivationGuards(
    prerequisites: LifecyclePrerequisites,
    organisationId: UUID,
    userId: UUID,
): List<
    TransitionGuard<
        MembershipLifecycleState,
        MembershipLifecycleTransition,
        LifecycleAggregate<MembershipLifecycleState>,
    >,
> =
    listOf(
        TransitionGuard {
            requireLifecycleGuard(
                prerequisites.organisationState(
                    organisationId,
                ) == OrganisationLifecycleState.ACTIVE,
                "Membership can be activated only for an active organisation.",
            )
        },
        TransitionGuard {
            requireLifecycleGuard(
                prerequisites.userState(userId) in
                    setOf(UserLifecycleState.ACTIVE, UserLifecycleState.INVITED),
                "Membership requires an active or invited user account.",
            )
        },
        TransitionGuard {
            requireLifecycleGuard(
                prerequisites.membershipIsBranchExempt(organisationId, userId) ||
                    prerequisites.membershipHasActiveBranchAssignment(organisationId, userId),
                "Membership requires an active branch assignment.",
            )
        },
        TransitionGuard {
            requireLifecycleGuard(
                prerequisites.membershipHasActiveRoleAssignment(organisationId, userId),
                "Membership requires an active role assignment.",
            )
        },
    )

private fun <S : Enum<S>, T : Enum<T>> userDefinition(
    transition: T,
    from: S,
    to: S,
    guards: List<TransitionGuard<S, T, LifecycleAggregate<S>>> = emptyList(),
): TransitionDefinition<S, T, LifecycleAggregate<S>> =
    TransitionDefinition(
        transition = transition,
        from = from,
        to = to,
        guards = guards,
    )

private typealias BranchLifecycleGuard =
    TransitionGuard<
        BranchLifecycleState,
        BranchLifecycleTransition,
        LifecycleAggregate<BranchLifecycleState>,
    >

private typealias UserLifecycleGuard =
    TransitionGuard<
        UserLifecycleState,
        UserLifecycleTransition,
        LifecycleAggregate<UserLifecycleState>,
    >

private fun branchActivationGuard(
    prerequisites: LifecyclePrerequisites,
    organisationId: UUID,
    action: String = "activated",
): BranchLifecycleGuard =
    TransitionGuard {
        requireLifecycleGuard(
            prerequisites.organisationState(organisationId) in
                setOf(
                    OrganisationLifecycleState.ACTIVE,
                    OrganisationLifecycleState.PROVISIONING,
                ),
            "A branch can be $action only for an active or provisioning organisation.",
        )
    }

private fun branchClosureGuard(
    prerequisites: LifecyclePrerequisites,
    organisationId: UUID,
    branchId: UUID,
    action: String = "closing",
): BranchLifecycleGuard =
    TransitionGuard { context ->
        requireLifecycleGuard(
            !prerequisites.branchHasActiveAssignments(organisationId, branchId),
            "Reassign or revoke active branch assignments before $action this branch.",
        )
        requireLifecycleGuard(
            !prerequisites.branchHasActiveChildren(organisationId, branchId),
            "Close or re-parent active child branches before $action this branch.",
        )
    }

private val PLATFORM_ORGANISATION_GUARD:
    TransitionGuard<
        OrganisationLifecycleState,
        OrganisationLifecycleTransition,
        LifecycleAggregate<OrganisationLifecycleState>,
    > =
    TransitionGuard { context ->
        requireLifecycleGuard(
            context.aggregate.aggregateId != PlatformOrganisation.ID.toString(),
            FoundationLifecycleDefinitions.PLATFORM_ORGANISATION_PROTECTED_DETAIL,
        )
    }

private fun userIdentityGuard(
    prerequisites: LifecyclePrerequisites,
    userId: UUID,
): UserLifecycleGuard =
    TransitionGuard {
        requireLifecycleGuard(
            prerequisites.userHasKeycloakIdentity(userId),
            "A user can be activated only after Keycloak identity linking is complete.",
        )
    }

private fun requireLifecycleGuard(
    condition: Boolean,
    message: String,
) {
    if (!condition) {
        throw TransitionGuardException(message)
    }
}

typealias OrganisationGraph =
    TransitionGraph<
        OrganisationLifecycleState,
        OrganisationLifecycleTransition,
        LifecycleAggregate<OrganisationLifecycleState>,
    >

typealias BranchGraph =
    TransitionGraph<
        BranchLifecycleState,
        BranchLifecycleTransition,
        LifecycleAggregate<BranchLifecycleState>,
    >

typealias UserGraph =
    TransitionGraph<
        UserLifecycleState,
        UserLifecycleTransition,
        LifecycleAggregate<UserLifecycleState>,
    >

typealias MembershipGraph =
    TransitionGraph<
        MembershipLifecycleState,
        MembershipLifecycleTransition,
        LifecycleAggregate<MembershipLifecycleState>,
    >
