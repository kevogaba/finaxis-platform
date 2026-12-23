package com.finaxis.platform.iam.application.port.outbound

import com.finaxis.platform.iam.domain.MembershipStatus
import com.finaxis.platform.iam.domain.UserStatus
import java.util.UUID

/** Persistence for provisioning the first platform administrators (#719). */
interface FirstPlatformAdministratorStore {
    /**
     * The users who hold [roleId] through an `ACTIVE` tenant-scope assignment in [organisationId],
     * each with its `user_account` row locked (`FOR UPDATE`, in id order) until the transaction
     * ends, so a first sign-in cannot settle one of them unseen.
     */
    fun lockHolders(
        organisationId: UUID,
        roleId: UUID,
    ): List<PlatformRoleHolder>

    /**
     * Which of [subjects] the application already knows, with the user each one is linked to. A
     * link that has ended (`unlinked_at`) counts: the subject is still known.
     */
    fun linkedSubjects(subjects: Collection<String>): Map<String, UUID>

    /**
     * Creates the `INVITED` user, its Keycloak link and its `ACTIVE` `ADMIN` membership, with the
     * next member number of the organisation, and returns the membership's id.
     */
    fun createIdentity(identity: NewPlatformIdentity): UUID
}

/** One holder of the platform role and what decides whether its grant counts. */
data class PlatformRoleHolder(
    val userId: UUID,
    val userStatus: UserStatus,
    val membershipId: UUID,
    val membershipStatus: MembershipStatus,
    val assignedBy: UUID?,
    /** The subjects of the user's Keycloak links that have not ended. */
    val liveSubjects: Set<String>,
)

/** The rows of one named identity to create. The account holds placeholders, no personal data. */
data class NewPlatformIdentity(
    val userId: UUID,
    val organisationId: UUID,
    val subject: String,
    val realmName: String,
)
