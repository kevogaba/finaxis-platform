package com.finaxis.platform.member

import java.time.LocalDate
import java.util.UUID

/** Where a member stands in the membership, as products see it. */
enum class MemberStandingStatus {
    /** An application: not yet admitted, refused or withdrawn. */
    NOT_ADMITTED,

    /** A member in good standing. */
    ACTIVE,

    /** Inactive for the dormancy period. */
    DORMANT,

    /** Suspended. */
    SUSPENDED,

    /** Leaving; clearance under way. */
    EXITING,

    /** Left. */
    EXITED,
}

/** Why a product may have to restrict a member (ADR 0062 "Catalogue"). */
enum class StandingReason {
    /** Any status but `ACTIVE`; a more specific reason accompanies it where one exists. */
    NOT_ACTIVE,

    /** The member is suspended. */
    SUSPENDED,

    /** The member is dormant. */
    DORMANT,

    /** The member is leaving. */
    EXITING,

    /**
     * An identity document has expired, the KYC review is overdue, or the business date is
     * unknown.
     */
    KYC_EXPIRED,

    /** Too few signatories can still sign for a joint, group or company member. */
    SIGNATORIES_INSUFFICIENT,

    /** The member has paid less for their compulsory shares than is due (ADR 0064 S8). */
    SHARE_BUILDUP_OVERDUE,

    /** The member is behind with their monthly non-withdrawable deposits (ADR 0068 N4). */
    BOSA_CONTRIBUTION_OVERDUE,
}

/**
 * A member's standing on the current business date. [kycCurrent] means only that nothing recorded
 * has expired and no review is overdue, not that the member's details are complete or verified.
 * [mandate] is null for an
 * individual.
 * [kycDueOn] is the next review date, null while no review is scheduled.
 */
data class MemberStanding(
    val memberId: UUID,
    val status: MemberStandingStatus,
    val kycCurrent: Boolean,
    val kycDueOn: LocalDate?,
    val restrictions: Set<StandingReason>,
    val mandate: MemberMandate?,
)

/**
 * The one way a product learns what a member may do (ADR 0062 D10). It asks no permission and
 * decides nothing: each product applies the reasons it cares about. Both answer null for an
 * unknown member, including another tenant's.
 */
interface MemberStandings {
    /**
     * The standing of [memberId], for showing or pre-checking. It reads from one snapshot, unless
     * the caller already has a transaction: it joins that one and promises no snapshot.
     */
    fun of(
        organisationId: UUID,
        memberId: UUID,
    ): MemberStanding?

    /**
     * The standing of [memberId] held until the caller's transaction ends, for an act that depends
     * on it. It requires a transaction, locks the member row and the signatories' `FOR SHARE`, and
     * holds the business date `FOR SHARE`. Call it before any lock of the product's own, and for
     * two members in ascending id order.
     *
     * Holding the business date before the posting claim and the organisation row is an exception
     * to the lock order of ADR 0026: a long act delays a date change, so keep it short.
     */
    fun lockForAct(
        organisationId: UUID,
        memberId: UUID,
    ): MemberStanding?
}
