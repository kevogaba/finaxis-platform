package com.finaxis.platform.member.application.kyc

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MemberBranchVisibility
import com.finaxis.platform.member.application.MemberAuditCommands
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.application.query.unseenMember
import com.finaxis.platform.member.domain.KycReviewStatus
import com.finaxis.platform.member.domain.MemberPermissions
import org.springframework.stereotype.Component
import java.util.UUID

/** A review with its member, both locked for one act. */
data class KycReviewInHand(
    val member: MemberRecord,
    val review: KycReview,
)

/**
 * What every act on a review holds first: the member row, then the review row. The member is found
 * by the authorised combined lookup (ADR 0030 point 6): where the caller may act is learnt before
 * the row is read, so an unknown id and a member of another branch are refused alike.
 */
@Component
class KycReviewLock(
    private val members: MemberStore,
    private val reviews: KycReviewStore,
    private val auditService: AuditService,
    private val secondPerson: KycReviewSecondPerson,
) {
    /** The member and their review, locked `FOR UPDATE`, where [visibility] allows the act. */
    fun lock(
        command: KycReviewActCommand,
        visibility: MemberBranchVisibility,
    ): KycReviewInHand {
        val member = lockMember(command, visibility)
        val review =
            reviews.lock(command.actor.organisationId, member.id, command.reviewId)
                ?: throw ResourceNotFoundException()
        return KycReviewInHand(member, review)
    }

    private fun lockMember(
        command: KycReviewActCommand,
        visibility: MemberBranchVisibility,
    ): MemberRecord {
        // Both codes are held somewhere, or the guard refused; no branch holds the two.
        if (visibility.isNone) throw MissingPermissionException(MemberPermissions.VIEW)
        return members.lock(
            command.actor.organisationId,
            command.memberId,
            visibility.restriction,
        ) ?: throw unseenMember(visibility)
    }

    /** Refuses a review not in [status], or written since the caller read it. */
    fun requireStatus(
        review: KycReview,
        status: KycReviewStatus,
        rowVersion: Long,
        code: String,
    ) {
        if (review.status != status) {
            throw ConflictException(
                code = code,
                safeDetail = "The review is not in a state that allows this.",
            )
        }
        if (review.rowVersion != rowVersion) {
            throw ConflictException(
                code = MemberErrors.KYC_REVIEW_STALE,
                safeDetail = "The review was written since it was read.",
            )
        }
    }

    /** As [requireStatus], for a submitted review. */
    fun requirePending(
        review: KycReview,
        rowVersion: Long,
    ) = requireStatus(
        review,
        KycReviewStatus.PENDING_APPROVAL,
        rowVersion,
        MemberErrors.KYC_REVIEW_NOT_PENDING,
    )

    /** Refuses anyone but the submitter, recording the refusal of [action]. */
    fun requireSubmitter(
        actorId: UUID,
        hand: KycReviewInHand,
        action: String,
    ) {
        if (hand.review.submittedBy == actorId) return
        deny(actorId, hand, action, MemberErrors.KYC_REVIEW_NOT_SUBMITTER)
        throw ForbiddenOperationException(
            code = MemberErrors.KYC_REVIEW_NOT_SUBMITTER,
            safeDetail = "Only the person who submitted a review may withdraw it.",
        )
    }

    /**
     * False for a second person. The submitter is refused as the decider, recording the refusal
     * of [action], unless the tenant's switch is off; then true: a self-approval, audited `HIGH`
     * by the caller. Call inside the act's write transaction.
     */
    fun requireSecondPerson(
        actorId: UUID,
        hand: KycReviewInHand,
        action: String,
    ): Boolean {
        if (hand.review.submittedBy != actorId) return false
        if (!secondPerson.requiredBy(hand.member.organisationId)) return true
        deny(actorId, hand, action, MemberErrors.KYC_REVIEW_CHECKER_IS_SUBMITTER)
        throw ForbiddenOperationException(
            code = MemberErrors.KYC_REVIEW_CHECKER_IS_SUBMITTER,
            safeDetail = "A review is decided by a second person.",
        )
    }

    private fun deny(
        actorId: UUID,
        hand: KycReviewInHand,
        action: String,
        refusalCode: String,
    ) {
        auditService.recordIndependently(
            MemberAuditCommands.denied(
                action,
                actorId,
                hand.member,
                refusalCode,
                kycReviewAuditFacts(hand.review),
            ),
        )
    }
}

/** Which review an act was on: its id, state and date, never a reason. */
fun kycReviewAuditFacts(review: KycReview): Map<String, Any> =
    mapOf(
        MemberAuditCommands.REVIEW_ID to review.id.toString(),
        MemberAuditCommands.REVIEW_STATUS to review.status.name,
        MemberAuditCommands.DUE_ON to review.dueOn.toString(),
    )
