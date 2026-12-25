package com.finaxis.platform.member.domain

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

/** The state of one KYC review (ADR 0062 W4). */
enum class KycReviewStatus {
    /** Waiting to be done. */
    DUE,

    /** Submitted and waiting for a second person. */
    PENDING_APPROVAL,

    /** Approved. */
    COMPLETED,

    /** Ended without being done; an exit cancels it (#547). */
    CANCELLED,

    ;

    /** Whether the review still has to be done; a member has at most one such review. */
    val open: Boolean get() = this == DUE || this == PENDING_APPROVAL
}

/** What a completed review found. */
enum class KycReviewOutcome {
    /** Nothing about the member had changed since the last review. */
    CONFIRMED,

    /** A change to the member was approved since the last review. */
    UPDATED,
}

/** The statuses of a member whose KYC is reviewed; dormant and suspended ones still are. */
val REVIEWABLE_STATUSES: Set<MemberStatus> =
    setOf(MemberStatus.ACTIVE, MemberStatus.DORMANT, MemberStatus.SUSPENDED)

private const val GRACE_DAYS = 90L
private const val SPREAD_MONTHS = 12L

/** When a KYC review falls due, for an interval of some months. */
object KycDueDates {
    /** The next date after an admission or a completed review on [from]. */
    fun next(
        from: LocalDate,
        months: Long,
    ): LocalDate = from.plusMonths(months)

    /**
     * The date of a member who has no open review when an interval applies to them: [months]
     * after [since], their admission or last completed review. A date within 90 days of [today]
     * is pushed to the 90th day and then spread over up to twelve months (never more than the
     * interval) by a fixed offset for the member, so that a society's existing members do not all
     * fall due together (decisions 15 and 36).
     */
    fun initial(
        memberId: UUID,
        since: LocalDate,
        months: Long,
        today: LocalDate,
    ): LocalDate {
        val natural = next(since, months)
        val floor = today.plusDays(GRACE_DAYS)
        if (!natural.isBefore(floor)) return natural
        val days = ChronoUnit.DAYS.between(floor, floor.plusMonths(minOf(months, SPREAD_MONTHS)))
        return floor.plusDays(Math.floorMod(stableHash(memberId), days))
    }

    /** The same for one member on every instance and release. */
    private fun stableHash(id: UUID): Long {
        val bytes =
            ByteBuffer
                .allocate(2 * Long.SIZE_BYTES)
                .putLong(id.mostSignificantBits)
                .putLong(id.leastSignificantBits)
                .array()
        return ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(bytes)).long
    }
}
