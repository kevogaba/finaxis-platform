package com.finaxis.platform.lending.domain

import java.time.Instant
import java.util.UUID

/** Where something one person proposes and another decides on stands. */
enum class DecisionStatus {
    /** It waits for a second person. */
    PENDING,

    /** It was approved. */
    APPROVED,

    /** A second person refused it, with a reason. */
    REJECTED,

    /** Its proposer took it back. */
    WITHDRAWN,

    /** It was approved, and a later one took its place. */
    SUPERSEDED,
}

/** Who proposed something and who decided on it. */
data class Decision(
    val status: DecisionStatus,
    val proposedBy: UUID,
    val proposedAt: Instant,
    val decidedBy: UUID?,
    val decidedAt: Instant?,
    val reason: String?,
    val selfApproved: Boolean,
) {
    /** Whether moving to [to] is the proposer [actorId] approving their own proposal. */
    fun approvedByProposer(
        to: DecisionStatus,
        actorId: UUID,
    ): Boolean = to == DecisionStatus.APPROVED && actorId == proposedBy
}
