package com.finaxis.platform.member.application

import java.util.UUID

/** The `SACCO_MEMBER` counter and the numbers already in use. */
interface MemberNumberStore {
    /** The value [takeNext] would give, without taking it or locking the counter. */
    fun peekNext(organisationId: UUID): Long

    /** Takes the next counter value, holding the counter's row lock until commit. */
    fun takeNext(organisationId: UUID): Long

    /**
     * Moves the counter so the next value taken is at least [atLeast], never backwards, holding
     * the counter's row lock until commit.
     */
    fun advanceTo(
        organisationId: UUID,
        atLeast: Long,
    )

    /** Whether a member of the tenant already holds [memberNumber]. */
    fun isTaken(
        organisationId: UUID,
        memberNumber: String,
    ): Boolean
}
