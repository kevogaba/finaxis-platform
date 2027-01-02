package com.finaxis.platform.member.application.acknowledgement

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.member.AcknowledgementCheck
import com.finaxis.platform.member.GuarantorEligibility
import com.finaxis.platform.member.application.MemberErrors
import org.springframework.stereotype.Component

/**
 * Whether a member may still agree to what they were asked: they may guarantee, and the product
 * that asked has nothing against it.
 */
@Component
class AcknowledgementConsent(
    private val eligibility: GuarantorEligibility,
    private val checks: List<AcknowledgementCheck>,
) {
    /** Refuses unless the member of the request in [hand], both locked, may agree to it now. */
    fun requirePossible(hand: AcknowledgementInHand) {
        val organisationId = hand.member.organisationId
        eligibility.requireEligible(organisationId, hand.member.id)
        val reasons =
            checks.flatMapTo(sortedSetOf()) {
                it.reasons(organisationId, hand.member.id, hand.acknowledgement.subjectRef)
            }
        if (reasons.isEmpty()) return
        throw ConflictException(
            code = MemberErrors.ACKNOWLEDGEMENT_NOT_POSSIBLE,
            safeDetail = "The member cannot agree to this now: ${reasons.joinToString()}.",
        )
    }
}
