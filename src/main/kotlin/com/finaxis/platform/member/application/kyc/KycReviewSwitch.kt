package com.finaxis.platform.member.application.kyc

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import org.springframework.stereotype.Component
import java.util.UUID

/** The switch of the decision on a KYC review (ADR 0066). */
@Component
class KycReviewSwitch :
    MakerCheckerSwitch(
        key = "require_maker_checker_for_kyc_reviews",
        label = "Require a second person to approve a KYC review",
        description =
            "When on, whoever submitted a KYC review cannot approve it or send it back.",
    )

/** Whether a tenant keeps the second person on a KYC review. */
@Component
class KycReviewSecondPerson(
    private val switches: MakerCheckerSwitches,
    private val kycReviewSwitch: KycReviewSwitch,
) {
    /** Call inside the deciding act's write transaction (see [MakerCheckerSwitches]). */
    fun requiredBy(organisationId: UUID): Boolean =
        switches.requiresSecondPerson(organisationId, kycReviewSwitch)
}
