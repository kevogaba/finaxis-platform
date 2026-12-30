package com.finaxis.platform.member

import java.util.UUID

/**
 * What nominees are called, for a product whose staff hand them money. It asks no permission; the
 * product authorises its own read, and stores no name.
 */
fun interface MemberNomineeNames {
    /** The full names of [relatedPartyIds] by id, ended records too; an unknown id is left out. */
    fun of(
        organisationId: UUID,
        relatedPartyIds: Set<UUID>,
    ): Map<UUID, String>
}
