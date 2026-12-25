package com.finaxis.platform.member.application.kyc

import com.finaxis.platform.member.domain.KycReviewOutcome
import com.finaxis.platform.member.domain.KycReviewStatus
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** One KYC review. The string form holds no reason. */
data class KycReview(
    val id: UUID,
    val organisationId: UUID,
    val memberId: UUID,
    val dueOn: LocalDate,
    val status: KycReviewStatus,
    val rowVersion: Long,
    val completedOn: LocalDate? = null,
    val outcome: KycReviewOutcome? = null,
    val submittedBy: UUID? = null,
    val submittedAt: Instant? = null,
    val decidedBy: UUID? = null,
    val decidedAt: Instant? = null,
    /** Why the latest submission was returned. Free text; never logged. */
    val returnReason: String? = null,
) {
    override fun toString(): String = "KycReview(id=$id, status=$status)"
}

/** A review to insert as `DUE`. */
data class NewKycReview(
    val organisationId: UUID,
    val memberId: UUID,
    val dueOn: LocalDate,
    val actorId: UUID,
)

/** A member who has no open review, with what a first due date is counted from. */
data class KycCandidate(
    val memberId: UUID,
    val admittedOn: LocalDate,
    val lastCompletedOn: LocalDate?,
)

/** One page of a member's reviews and the total of all of them. */
data class KycReviewPage(
    val items: List<KycReview>,
    val totalItems: Long,
)

/** A review in the work list, with what names its member. */
data class QueuedKycReview(
    val review: KycReview,
    val memberNumber: String?,
    val displayName: String,
) {
    override fun toString(): String = "QueuedKycReview(review=${review.id})"
}

/** One page of the work list and the total of all matches. */
data class QueuedKycReviewPage(
    val items: List<QueuedKycReview>,
    val totalItems: Long,
)

/**
 * Which open reviews to list: [visibleBranchIds] null means every home branch. A review is listed
 * when it is due before [dueBefore] and on or after [dueFrom], each ignored when null.
 */
data class KycReviewSearch(
    val organisationId: UUID,
    val visibleBranchIds: Set<UUID>?,
    val statuses: Set<KycReviewStatus>,
    val dueBefore: LocalDate?,
    val dueFrom: LocalDate?,
    val page: Int,
    val size: Int,
)

/** The persistence port of `kyc_review`. Every statement is restricted to one tenant. */
@Suppress("TooManyFunctions") // One method per query of the port.
interface KycReviewStore {
    /** Inserts a `DUE` review; false when the member already has an open one. */
    fun open(review: NewKycReview): Boolean

    /** The member's open review's due date, or null. */
    fun openDueOn(
        organisationId: UUID,
        memberId: UUID,
    ): LocalDate?

    /** The member's review [reviewId], locked `FOR UPDATE`, or null. */
    fun lock(
        organisationId: UUID,
        memberId: UUID,
        reviewId: UUID,
    ): KycReview?

    /** When the member's last completed review was decided, or null. */
    fun lastCompletedAt(
        organisationId: UUID,
        memberId: UUID,
    ): Instant?

    /** A page of the member's reviews, newest first. */
    fun ofMember(
        organisationId: UUID,
        memberId: UUID,
        page: Int,
        size: Int,
    ): KycReviewPage

    /** A page of the reviews matching [search] of members not erased, by due date then id. */
    fun search(search: KycReviewSearch): QueuedKycReviewPage

    /** Writes the progress of the locked [before] from [after] and bumps the `row_version`. */
    fun update(
        before: KycReview,
        after: KycReview,
        actorId: UUID,
    ): KycReview

    /** Cancels the member's open review, if any, as happens when they leave. */
    fun cancelOpen(
        organisationId: UUID,
        memberId: UUID,
        actorId: UUID,
    )

    /**
     * At most [limit] admitted members who are reviewed and have no open review, their rows locked
     * until the transaction ends; a member locked by somebody else is left for the next call.
     */
    fun lockWithoutOpenReview(
        organisationId: UUID,
        limit: Int,
    ): List<KycCandidate>
}
