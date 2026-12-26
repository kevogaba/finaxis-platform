package com.finaxis.platform.member.application.dormancy

import java.time.LocalDate
import java.util.UUID

/** An `ACTIVE` member and the day they were admitted. */
data class DormancyCandidate(
    val memberId: UUID,
    val admittedOn: LocalDate,
)

/** The reads of the dormancy job. Every statement is restricted to one tenant. */
interface MemberDormancyStore {
    /** Up to [limit] `ACTIVE` members with an id after [after], in id order. */
    fun activeMembers(
        organisationId: UUID,
        after: UUID?,
        limit: Int,
    ): List<DormancyCandidate>

    /**
     * The business date on which each of [memberIds] last became `ACTIVE`, for those the history
     * says so of: admission, reactivation, a lifted suspension or a cancelled exit.
     */
    fun lastBecameActive(
        organisationId: UUID,
        memberIds: Set<UUID>,
    ): Map<UUID, LocalDate>
}
