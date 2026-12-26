package com.finaxis.platform.member

import java.time.LocalDate
import java.util.UUID

/**
 * A reason another module knows against a member's standing (#560, ADR 0064 S8). A module keeping
 * such a rule implements it, and [MemberStandings] adds what it answers. It decides nothing: each
 * product applies the reasons it cares about.
 */
fun interface MemberStandingContributor {
    /**
     * The reasons against [memberId], who was admitted and is not leaving, on the business date
     * [today]. It reads only, in the caller's transaction, and answers none for a tenant that has
     * not set the rule up.
     */
    fun reasons(
        organisationId: UUID,
        memberId: UUID,
        today: LocalDate,
    ): Set<StandingReason>
}
