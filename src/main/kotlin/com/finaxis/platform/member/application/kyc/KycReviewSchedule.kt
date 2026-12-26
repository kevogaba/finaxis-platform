package com.finaxis.platform.member.application.kyc

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.domain.KycDueDates
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** How many members one call of [KycReviewSchedule.openMissing] takes. */
const val KYC_OPEN_BATCH = 500

/**
 * Sets the dates of KYC reviews from the tenant's pack (`kyc_refresh_months`, ADR 0062 W4). A pack
 * that states no interval, or a tenant with no pack, gets no review and no date; a review already
 * open stays. Any other refusal of the policy is not "no interval" and fails the act.
 */
@Component
class KycReviewSchedule(
    private val reviews: KycReviewStore,
    private val policy: RegulatoryPolicy,
    private val businessDates: MemberBusinessDateLookup,
) {
    /**
     * Opens the review that follows an admission or a completed review on [from], in the caller's
     * transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun openNext(
        organisationId: UUID,
        memberId: UUID,
        from: LocalDate,
        actorId: UUID,
    ) {
        val months = intervalMonths(organisationId, from) ?: return
        val dueOn = KycDueDates.next(from, months)
        reviews.open(NewKycReview(organisationId, memberId, dueOn, actorId))
    }

    /**
     * Opens a review for each of [memberIds], who were just imported with nothing verified: at
     * least 90 days out and spread over up to twelve months (decision 50), whether or not the
     * pack states a review interval.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun openImported(
        organisationId: UUID,
        memberIds: List<UUID>,
        today: LocalDate,
        actorId: UUID,
    ) {
        val months = intervalMonths(organisationId, today) ?: IMPORT_SPREAD_MONTHS
        memberIds.forEach {
            val dueOn = KycDueDates.spread(it, months, today)
            reviews.open(NewKycReview(organisationId, it, dueOn, actorId))
        }
    }

    /**
     * Opens reviews for up to [KYC_OPEN_BATCH] admitted members who have none, as happens when an
     * interval is first published, and answers how many; a full batch means there may be more.
     * It asks no permission: [KycReviewDaily] is its one caller, with [actorId] the system actor.
     */
    @Transactional
    fun openMissing(
        organisationId: UUID,
        actorId: UUID,
    ): Int {
        val today = businessDates.currentBusinessDate(organisationId) ?: return 0
        val months = intervalMonths(organisationId, today) ?: return 0
        return reviews.lockWithoutOpenReview(organisationId, KYC_OPEN_BATCH).count {
            val since = it.lastCompletedOn ?: it.admittedOn
            val dueOn = KycDueDates.initial(it.memberId, since, months, today)
            reviews.open(NewKycReview(organisationId, it.memberId, dueOn, actorId))
        }
    }

    private fun intervalMonths(
        organisationId: UUID,
        on: LocalDate,
    ): Long? =
        try {
            policy.forTenant(organisationId, on).identity.kycRefreshMonths()
        } catch (refusal: ConflictException) {
            if (refusal.code !in ABSENT) throw refusal
            null
        }

    private companion object {
        const val IMPORT_SPREAD_MONTHS = 12L

        val ABSENT =
            setOf(RegulatoryPolicyErrors.BINDING_MISSING, RegulatoryPolicyErrors.PARAMETER_MISSING)
    }
}
