package com.finaxis.platform.member.domain

/**
 * What a status request asks, each with the one state it starts from and the edge it drives
 * (ADR 0062 W1).
 */
enum class MemberStatusChangeKind(
    val from: MemberStatus,
    val transition: MemberTransition,
) {
    /** Suspends an active member. */
    SUSPEND(MemberStatus.ACTIVE, MemberTransition.SUSPEND),

    /** Lifts a suspension. */
    LIFT(MemberStatus.SUSPENDED, MemberTransition.LIFT_SUSPENSION),

    /** Makes a dormant member active again. */
    REACTIVATE(MemberStatus.DORMANT, MemberTransition.REACTIVATE),
}

/** Where a status request stands; only `PENDING` moves. */
enum class MemberStatusRequestStatus {
    /** Waiting for a second person. */
    PENDING,

    /** Approved and applied. */
    APPROVED,

    /** Refused by a second person, with a reason. */
    REJECTED,

    /** Taken back by whoever asked. */
    WITHDRAWN,
}
