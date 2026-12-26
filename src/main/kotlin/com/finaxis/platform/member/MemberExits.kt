package com.finaxis.platform.member

import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/** An exit that is under way: which one, why the member leaves and when it was recorded. */
data class OpenMemberExit(
    val exitId: UUID,
    val kind: MemberExitKind,
    val recordedAt: Instant,
)

/** A current nominee, by the id of their record, and the percentage they are to receive. */
data class MemberNominee(
    val relatedPartyId: UUID,
    val percent: BigDecimal,
)

/**
 * What a product that holds something of a member may know of their exit (ADR 0064 S1): ids, kinds
 * and percentages, never a name or a contact. The caller authorises the read.
 */
interface MemberExits {
    /** The exit of [memberId] that is under way, or null; it exists while they are `EXITING`. */
    fun open(
        organisationId: UUID,
        memberId: UUID,
    ): OpenMemberExit?

    /** The current nominees of [memberId], in the order they were added. */
    fun nominees(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberNominee>
}
