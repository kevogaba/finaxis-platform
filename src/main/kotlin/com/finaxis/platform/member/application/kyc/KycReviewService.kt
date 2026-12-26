package com.finaxis.platform.member.application.kyc

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.MemberApplicationRequirements
import com.finaxis.platform.member.application.MemberApprovalGate
import com.finaxis.platform.member.application.MemberAuditCommands
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.change.MemberRevisionStore
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.application.refusal
import com.finaxis.platform.member.application.requireNotErased
import com.finaxis.platform.member.application.requireStatedReason
import com.finaxis.platform.member.application.selfApprovalFacts
import com.finaxis.platform.member.domain.KycReviewOutcome
import com.finaxis.platform.member.domain.KycReviewStatus
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.REVIEWABLE_STATUSES
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

/** An act on one review, naming the version of the review it was read at. */
data class KycReviewActCommand(
    val actor: MemberActor,
    val memberId: UUID,
    val reviewId: UUID,
    val rowVersion: Long,
)

/** A submission sent back, and why. The string form holds no reason. */
data class ReturnKycReviewCommand(
    val act: KycReviewActCommand,
    val reason: String,
) {
    init {
        requireStatedReason(reason)
    }

    override fun toString(): String = "ReturnKycReviewCommand(review=${act.reviewId})"
}

/**
 * What submitting and approving a review both ask (ADR 0062 W4): the member is admitted and not
 * leaving, no change waits for a second person, nothing recorded has expired and the pack's
 * required identifiers and documents are there, as at submission of an application.
 */
@Component
class KycReviewRequirements(
    private val businessDates: MemberBusinessDateLookup,
    private val policy: RegulatoryPolicy,
    private val revisions: MemberRevisionStore,
    private val requirements: MemberApplicationRequirements,
) {
    /** Refuses the first unmet one, or answers the business date, held. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun require(member: MemberRecord): LocalDate {
        member.requireNotErased()
        requireReviewable(member)
        val today =
            businessDates.lockCurrentBusinessDate(member.organisationId)
                ?: throw ConflictException(
                    code = MemberErrors.BUSINESS_DATE_MISSING,
                    safeDetail = "The organisation has no business date.",
                )
        val pack = policy.forTenant(member.organisationId, today)
        requirements
            .refreshChecks(member, today, pack)
            .asSequence()
            .flatMap { check -> check() }
            .firstOrNull()
            ?.let { throw it.refusal() }
        return today
    }

    private fun requireReviewable(member: MemberRecord) {
        if (member.status !in REVIEWABLE_STATUSES) {
            throw ConflictException(
                code = MemberErrors.KYC_REVIEW_NOT_ALLOWED,
                safeDetail = "Only an active, dormant or suspended member is reviewed.",
            )
        }
        if (revisions.pendingId(member.organisationId, member.id) != null) {
            throw ConflictException(
                code = MemberErrors.CHANGE_PENDING,
                safeDetail = "The member's pending change is decided first.",
            )
        }
    }
}

/**
 * The writes that move a review on. An approval completes it and, where the pack states an
 * interval, opens the next one.
 */
@Component
class KycReviewProgress(
    private val reviews: KycReviewStore,
    private val revisions: MemberRevisionStore,
    private val schedule: KycReviewSchedule,
    private val clock: Clock,
) {
    /** The due review, submitted by [actorId]. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun submit(
        review: KycReview,
        actorId: UUID,
    ): KycReview =
        reviews.update(
            review,
            review.copy(
                status = KycReviewStatus.PENDING_APPROVAL,
                submittedBy = actorId,
                submittedAt = clock.instant(),
                returnReason = null,
            ),
            actorId,
        )

    /** The submitted review, due again, with why when it was returned. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun back(
        review: KycReview,
        reason: String?,
        actorId: UUID,
    ): KycReview =
        reviews.update(
            review,
            review.copy(
                status = KycReviewStatus.DUE,
                submittedBy = null,
                submittedAt = null,
                returnReason = reason,
            ),
            actorId,
        )

    /** The completed review. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun complete(
        review: KycReview,
        today: LocalDate,
        actorId: UUID,
    ): KycReview {
        val changed =
            revisions.approvedSince(
                review.organisationId,
                review.memberId,
                reviews.lastCompletedAt(review.organisationId, review.memberId),
            )
        val completed =
            reviews.update(
                review,
                review.copy(
                    status = KycReviewStatus.COMPLETED,
                    completedOn = today,
                    outcome =
                        if (changed) KycReviewOutcome.UPDATED else KycReviewOutcome.CONFIRMED,
                    decidedBy = actorId,
                    decidedAt = clock.instant(),
                ),
                actorId,
            )
        schedule.openNext(review.organisationId, review.memberId, today, actorId)
        return completed
    }
}

/**
 * Submits, withdraws, approves and returns a member's KYC review (ADR 0062 W4). Submission needs
 * `member.capture` and a second person with `member_change.approve` decides, each at the home
 * branch. Every act holds the member row, then the review row. A member a legacy import brought in
 * (#549) is approved only once every identity number a document proves is verified.
 */
@Service
class KycReviewService(
    private val guard: MemberPermissionGuard,
    private val locks: KycReviewLock,
    private val checks: KycReviewRequirements,
    private val progress: KycReviewProgress,
    private val gate: MemberApprovalGate,
    private val auditService: AuditService,
) {
    /** States that the member's details are still right. */
    @Transactional
    fun submit(command: KycReviewActCommand): KycReview {
        val hand = hold(command, MemberPermissions.CAPTURE)
        locks.requireStatus(
            hand.review,
            KycReviewStatus.DUE,
            command.rowVersion,
            MemberErrors.KYC_REVIEW_NOT_DUE,
        )
        checks.require(hand.member)
        val actorId = command.actor.actorId
        val submitted = progress.submit(hand.review, actorId)
        record(MemberAuditActions.KYC_REVIEW_SUBMIT, actorId, hand.member, submitted)
        return submitted
    }

    /** Takes back a submission, by its submitter. */
    @Transactional
    fun withdraw(command: KycReviewActCommand): KycReview {
        val hand = hold(command, MemberPermissions.CAPTURE)
        locks.requirePending(hand.review, command.rowVersion)
        val actorId = command.actor.actorId
        locks.requireSubmitter(actorId, hand, MemberAuditActions.KYC_REVIEW_WITHDRAW)
        val due = progress.back(hand.review, null, actorId)
        record(MemberAuditActions.KYC_REVIEW_WITHDRAW, actorId, hand.member, due)
        return due
    }

    /** Completes a submitted review, by a second person unless the switch is off. */
    @Transactional
    fun approve(command: KycReviewActCommand): KycReview {
        val hand = hold(command, MemberPermissions.CHANGE_APPROVE)
        locks.requirePending(hand.review, command.rowVersion)
        val actorId = command.actor.actorId
        val own =
            locks.requireSecondPerson(actorId, hand, MemberAuditActions.KYC_REVIEW_APPROVE)
        val today = checks.require(hand.member)
        // Nobody saw an imported member's documents; an application's numbers were checked.
        if (hand.member.importBatchId != null) gate.requireVerified(hand.member)
        val completed = progress.complete(hand.review, today, actorId)
        record(
            MemberAuditActions.KYC_REVIEW_APPROVE,
            actorId,
            hand.member,
            completed,
            mapOf(MemberAuditCommands.OUTCOME_CODE to checkNotNull(completed.outcome).name) +
                selfApprovalFacts(own),
        )
        return completed
    }

    /**
     * Sends a submission back to be done again, by a second person unless the switch is off,
     * with a reason.
     */
    @Transactional
    fun sendBack(command: ReturnKycReviewCommand): KycReview {
        val act = command.act
        val hand = hold(act, MemberPermissions.CHANGE_APPROVE)
        locks.requirePending(hand.review, act.rowVersion)
        val actorId = act.actor.actorId
        val own =
            locks.requireSecondPerson(actorId, hand, MemberAuditActions.KYC_REVIEW_RETURN)
        val due = progress.back(hand.review, command.reason, actorId)
        record(
            MemberAuditActions.KYC_REVIEW_RETURN,
            actorId,
            hand.member,
            due,
            mapOf(MemberAuditCommands.REASON_LENGTH to command.reason.length) +
                selfApprovalFacts(own),
        )
        return due
    }

    private fun hold(
        command: KycReviewActCommand,
        permission: String,
    ): KycReviewInHand {
        val actor = command.actor
        return locks.lock(
            command,
            guard.mutationBranchVisibility(actor.actorId, actor.organisationId, permission),
        )
    }

    private fun record(
        action: String,
        actorId: UUID,
        member: MemberRecord,
        review: KycReview,
        facts: Map<String, Any> = emptyMap(),
    ) {
        auditService.record(
            MemberAuditCommands.success(
                action,
                actorId,
                member,
                kycReviewAuditFacts(review) + facts,
            ),
        )
    }
}
