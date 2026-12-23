package com.finaxis.platform.iam.application.bootstrap

import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.persistence.TransactionLockBound
import com.finaxis.platform.common.transitions.TransitionCommand
import com.finaxis.platform.iam.application.authorization.PermissionCacheInvalidator
import com.finaxis.platform.iam.application.port.outbound.FirstPlatformAdministratorStore
import com.finaxis.platform.iam.application.port.outbound.IamAdministrationPersistence
import com.finaxis.platform.iam.application.port.outbound.NewPlatformIdentity
import com.finaxis.platform.iam.application.port.outbound.PlatformRoleHolder
import com.finaxis.platform.iam.application.role.RoleScopeType
import com.finaxis.platform.iam.domain.BootstrapIdentities
import com.finaxis.platform.iam.domain.MembershipStatus
import com.finaxis.platform.iam.domain.RoleStatus
import com.finaxis.platform.iam.domain.UserStatus
import com.finaxis.platform.lifecycle.application.FoundationLifecycleService
import com.finaxis.platform.lifecycle.application.MembershipTransitionCommand
import com.finaxis.platform.lifecycle.domain.MembershipLifecycleTransition
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.Duration
import java.util.UUID

/** What to provision: the named subjects, and where their tokens come from. */
data class FirstPlatformAdministratorRequest(
    val subjects: List<String>,
    /** The one issuer the application accepts tokens from; recorded on the audit row. */
    val issuer: String,
    val realmName: String,
)

/** The closed set of things a run can do. */
enum class FirstPlatformAdministratorOutcome {
    /** Grants were created, withdrawn, or both. */
    PROVISIONED,

    /** Every named subject already holds its grant, which nobody has used yet. */
    UNCHANGED,

    /** A platform administrator who has signed in exists, so the setting is ignored. */
    ALREADY_PROVISIONED,

    /** Refused: not one or two distinct lower-case UUIDs. */
    INVALID_SETTING,

    /** Refused: the platform super administrator role is absent or not `ACTIVE`. */
    ROLE_UNAVAILABLE,

    /** Refused: a named subject belongs to an account the application already knows. */
    SUBJECT_ALREADY_KNOWN,
}

/** The outcome of a run; every id is a `user_account` id, never a subject. */
data class FirstPlatformAdministratorResult(
    val outcome: FirstPlatformAdministratorOutcome,
    val createdUserIds: List<UUID> = emptyList(),
    val withdrawnUserIds: List<UUID> = emptyList(),
    val knownUserIds: List<UUID> = emptyList(),
)

/**
 * Makes the named identities platform administrators while none exists (#719, ADR 0061 open item
 * (b)). **It grants the highest privilege in the system, without a caller or a permission check**:
 * only the start-up runner may call it (`FirstPlatformAdministratorRuleTests`).
 *
 * The rules, all inside one transaction under the platform role's lock, which serialises concurrent
 * starts (ADR 0035):
 * - **A settled administrator ends it.** Settled means an `ACTIVE` tenant-scope assignment of the
 *   role, an `ACTIVE` `PLATFORM` membership, an `ACTIVE` user with a live Keycloak link, and not a
 *   seeded bootstrap user.
 * - **New identities only.** A subject the application already knows is never granted anything, so
 *   a leftover setting cannot give back access that was taken away. One such subject refuses the
 *   whole run.
 * - **An unclaimed grant can be corrected.** A grant made here whose person has never signed in is
 *   kept while its subject is named, and withdrawn once it is not.
 *
 * No audit row or result carries a subject, an email, a name or the configured value.
 */
@Service
class FirstPlatformAdministratorService(
    private val store: FirstPlatformAdministratorStore,
    private val administration: IamAdministrationPersistence,
    private val lifecycle: FoundationLifecycleService,
    private val lockBound: TransactionLockBound,
    private val auditService: AuditService,
    private val permissionCache: PermissionCacheInvalidator,
) {
    /** Runs the rules of the class KDoc for [request]. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun provision(request: FirstPlatformAdministratorRequest): FirstPlatformAdministratorResult {
        if (!isValid(request.subjects)) {
            return FirstPlatformAdministratorResult(
                FirstPlatformAdministratorOutcome.INVALID_SETTING,
            )
        }
        lockBound.applyToCurrentTransaction(LOCK_TIMEOUT)
        val role = administration.lockRole(PlatformOrganisation.ID, PLATFORM_SUPER_ADMIN_ROLE_ID)
        if (role?.status != RoleStatus.ACTIVE) {
            return FirstPlatformAdministratorResult(
                FirstPlatformAdministratorOutcome.ROLE_UNAVAILABLE,
            )
        }
        // A new statement after the lock, so it sees what an earlier holder of it committed.
        val holders = store.lockHolders(PlatformOrganisation.ID, PLATFORM_SUPER_ADMIN_ROLE_ID)
        return if (holders.any(::isSettled)) {
            FirstPlatformAdministratorResult(FirstPlatformAdministratorOutcome.ALREADY_PROVISIONED)
        } else {
            reconcile(request, holders.filter(::isUnclaimed))
        }
    }

    /** Judges every named subject before writing anything, then withdraws and creates. */
    private fun reconcile(
        request: FirstPlatformAdministratorRequest,
        unclaimed: List<PlatformRoleHolder>,
    ): FirstPlatformAdministratorResult {
        val linked = store.linkedSubjects(request.subjects)
        val refused =
            linked
                .filterNot { (subject, userId) ->
                    unclaimed.any { it.userId == userId && subject in it.liveSubjects }
                }.values
                .distinct()
        if (refused.isNotEmpty()) {
            refused.forEach(::recordRefusal)
            return FirstPlatformAdministratorResult(
                FirstPlatformAdministratorOutcome.SUBJECT_ALREADY_KNOWN,
                knownUserIds = refused,
            )
        }
        val withdrawn =
            unclaimed.filter { holder -> holder.liveSubjects.none { it in request.subjects } }
        withdrawn.forEach { withdraw(it, request.issuer) }
        val created =
            request.subjects.filterNot(linked::containsKey).map { create(it, request) }
        val changed = created.isNotEmpty() || withdrawn.isNotEmpty()
        return FirstPlatformAdministratorResult(
            if (changed) {
                FirstPlatformAdministratorOutcome.PROVISIONED
            } else {
                FirstPlatformAdministratorOutcome.UNCHANGED
            },
            createdUserIds = created,
            withdrawnUserIds = withdrawn.map(PlatformRoleHolder::userId),
        )
    }

    private fun create(
        subject: String,
        request: FirstPlatformAdministratorRequest,
    ): UUID {
        // Needed before the insert: the placeholder username and email carry the user's id.
        val userId = uuidV7()
        val membershipId =
            store.createIdentity(
                NewPlatformIdentity(userId, PlatformOrganisation.ID, subject, request.realmName),
            )
        val assignmentId =
            administration.assignRole(
                PlatformOrganisation.ID,
                userId,
                PLATFORM_SUPER_ADMIN_ROLE_ID,
                RoleScopeType.TENANT,
                null,
                SystemActor.ID,
            )
        record(PROVISION_ACTION, userId, Grant(membershipId, assignmentId, request.issuer))
        return userId
    }

    private fun withdraw(
        holder: PlatformRoleHolder,
        issuer: String,
    ) {
        val assignmentId =
            checkNotNull(
                administration.activeRoleAssignment(
                    PlatformOrganisation.ID,
                    holder.userId,
                    PLATFORM_SUPER_ADMIN_ROLE_ID,
                    RoleScopeType.TENANT,
                    null,
                ),
            ) { "A locked holder has no active assignment." }
        lifecycle.transition(
            MembershipTransitionCommand(
                organisationId = PlatformOrganisation.ID,
                membershipId = holder.membershipId,
                transition = MembershipLifecycleTransition.REVOKE,
                command = TransitionCommand(reason = WITHDRAWAL_REASON),
            ),
        )
        administration.revokeRole(
            PlatformOrganisation.ID,
            holder.userId,
            PLATFORM_SUPER_ADMIN_ROLE_ID,
            RoleScopeType.TENANT,
            null,
            SystemActor.ID,
        )
        permissionCache.evictMembershipAfterCompletion(holder.membershipId)
        record(WITHDRAW_ACTION, holder.userId, Grant(holder.membershipId, assignmentId, issuer))
    }

    private fun record(
        action: String,
        userId: UUID,
        grant: Grant,
    ) {
        auditService.record(
            auditCommand(action, userId, AuditOutcome.SUCCESS).copy(
                metadata =
                    mapOf(
                        "membershipId" to grant.membershipId.toString(),
                        "roleAssignmentId" to grant.assignmentId.toString(),
                        "source" to "startup_setting",
                        "issuer" to grant.issuer,
                    ),
            ),
        )
    }

    private fun recordRefusal(userId: UUID) {
        auditService.recordIndependently(
            auditCommand(PROVISION_ACTION, userId, AuditOutcome.DENIED).copy(
                reason = FirstPlatformAdministratorOutcome.SUBJECT_ALREADY_KNOWN.name,
            ),
        )
    }

    private fun auditCommand(
        action: String,
        userId: UUID,
        outcome: AuditOutcome,
    ) = AuditCommand(
        actorType = "SYSTEM",
        actorId = SystemActor.ID.toString(),
        tenantId = PlatformOrganisation.ID.toString(),
        action = action,
        resourceType = "USER_ACCOUNT",
        resourceId = userId.toString(),
        subjectUserId = userId.toString(),
        outcome = outcome,
        // Explicit: the policy would answer INFO for a success, which retention may delete.
        severity = AuditSeverity.HIGH,
    )

    private fun isValid(subjects: List<String>): Boolean =
        subjects.size in 1..MAX_SUBJECTS &&
            subjects.distinct().size == subjects.size &&
            subjects.all(SUBJECT::matches)

    private fun isSettled(holder: PlatformRoleHolder): Boolean =
        holder.userStatus == UserStatus.ACTIVE &&
            holder.membershipStatus == MembershipStatus.ACTIVE &&
            holder.liveSubjects.isNotEmpty() &&
            holder.userId !in BootstrapIdentities.USER_IDS

    private fun isUnclaimed(holder: PlatformRoleHolder): Boolean =
        holder.userStatus == UserStatus.INVITED &&
            holder.membershipStatus == MembershipStatus.ACTIVE &&
            holder.assignedBy == SystemActor.ID &&
            holder.userId !in BootstrapIdentities.USER_IDS

    private data class Grant(
        val membershipId: UUID,
        val assignmentId: UUID,
        val issuer: String,
    )

    private companion object {
        const val MAX_SUBJECTS = 2
        const val PROVISION_ACTION = "platform_administrator.provision_first"
        const val WITHDRAW_ACTION = "platform_administrator.withdraw_unclaimed"
        const val WITHDRAWAL_REASON =
            "First platform administrator never signed in and is no longer named."
        val LOCK_TIMEOUT: Duration = Duration.ofSeconds(5)
        val PLATFORM_SUPER_ADMIN_ROLE_ID: UUID =
            UUID.fromString("50000000-0000-0000-0000-000000000001")

        /** A canonical lower-case UUID, which an email or a username typed by mistake is not. */
        val SUBJECT = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}
