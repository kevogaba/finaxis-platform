package com.finaxis.platform.member.application.kyc

import com.finaxis.platform.member.domain.KycReminderStage
import java.time.LocalDate
import java.util.UUID

/** A `DUE` review whose member has not yet had the reminder of the stage asked for. */
data class ReviewToRemind(
    val reviewId: UUID,
    val memberId: UUID,
    val dueOn: LocalDate,
)

/** An identifier or identity document of a member, and the day it expires. */
data class ExpiringEvidence(
    val subjectId: UUID,
    val memberId: UUID,
    val expiresOn: LocalDate,
    val identifier: Boolean,
)

/**
 * What the daily reminders read and write. Only members whose KYC is reviewed (active, dormant or
 * suspended) and who are not erased are answered. Every statement is restricted to one tenant.
 */
interface KycReminderStore {
    /**
     * At most [limit] `DUE` reviews whose date is in the span of [stage] on [today] and that have
     * had no reminder of it or a later one, locked until the transaction ends; a review locked by
     * somebody else is left for the next run.
     */
    fun lockReviewsToRemind(
        organisationId: UUID,
        stage: KycReminderStage,
        today: LocalDate,
        limit: Int,
    ): List<ReviewToRemind>

    /**
     * Records that the reminder of [stage] was asked for. The review's `row_version` stays: a
     * reminder is no write an officer's act can be stale against.
     */
    fun markReminded(
        organisationId: UUID,
        reviewId: UUID,
        stage: KycReminderStage,
        actorId: UUID,
    )

    /**
     * The first [limit] members after [after], by id, who hold a current identifier or identity
     * document expiring between [from] and [to] inclusive.
     */
    fun membersWithExpiring(
        organisationId: UUID,
        from: LocalDate,
        to: LocalDate,
        after: UUID?,
        limit: Int,
    ): List<UUID>

    /** Those identifiers and documents of [memberIds]. */
    fun expiring(
        organisationId: UUID,
        memberIds: List<UUID>,
        from: LocalDate,
        to: LocalDate,
    ): List<ExpiringEvidence>
}
