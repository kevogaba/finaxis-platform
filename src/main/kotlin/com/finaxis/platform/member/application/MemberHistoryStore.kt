package com.finaxis.platform.member.application

import java.time.Instant
import java.util.UUID

/**
 * One transition of a member; [reason] is filled for the latest return, rejection or withdrawal.
 */
data class MemberTransitionEntry(
    val id: UUID,
    val transition: String,
    val fromStatus: String,
    val toStatus: String,
    val occurredAt: Instant,
    val actorId: UUID?,
    val reason: String? = null,
) {
    override fun toString(): String = "MemberTransitionEntry(id=$id, transition=$transition)"
}

/** One page of transitions, newest first, and the total. */
data class MemberTransitionPage(
    val items: List<MemberTransitionEntry>,
    val totalItems: Long,
)

/** Reads of `member_transition_log`. Every statement is restricted to one tenant. */
interface MemberHistoryStore {
    /** Who last approved, rejected or returned the application since it was last submitted. */
    fun decidedBy(
        organisationId: UUID,
        memberId: UUID,
    ): UUID?

    /** The by-law version the latest submission recorded, null when there is none. */
    fun submittedBylawVersion(
        organisationId: UUID,
        memberId: UUID,
    ): UUID?

    /** The newest return, rejection or withdrawal, which `member.status_reason` explains. */
    fun latestReasonedId(
        organisationId: UUID,
        memberId: UUID,
    ): UUID?

    /** A page of the member's transitions, newest first. */
    fun page(
        organisationId: UUID,
        memberId: UUID,
        page: Int,
        size: Int,
    ): MemberTransitionPage
}
