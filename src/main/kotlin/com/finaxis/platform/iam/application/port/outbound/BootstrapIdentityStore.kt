package com.finaxis.platform.iam.application.port.outbound

import java.util.UUID

/**
 * Reads what the bootstrap identity start-up check needs (#477): the `ACTIVE` memberships of the
 * seeded bootstrap identities, so that a production environment can be refused while one exists.
 */
interface BootstrapIdentityStore {
    /** Every `ACTIVE` membership, in any organisation (`PLATFORM` included), of the given users. */
    fun activeMemberships(userIds: Set<UUID>): List<ActiveBootstrapMembership>
}

/** One `ACTIVE` membership of a bootstrap identity: its membership, organisation and user ids. */
data class ActiveBootstrapMembership(
    val membershipId: UUID,
    val organisationId: UUID,
    val userId: UUID,
)
