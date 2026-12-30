package com.finaxis.platform.member

import java.util.UUID

/**
 * The branch of each of several members, for a product that lists what is about members of many
 * branches. It asks no permission; the product authorises its own read.
 */
fun interface MemberHomeBranches {
    /** The current home branch of each of [memberIds]; one the tenant does not have is absent. */
    fun of(
        organisationId: UUID,
        memberIds: Set<UUID>,
    ): Map<UUID, UUID>
}
