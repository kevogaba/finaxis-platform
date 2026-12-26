package com.finaxis.platform.member.application

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import org.springframework.stereotype.Component
import java.util.UUID

/** The switch of verifying identity numbers and completing the checks (ADR 0066). */
@Component
class IdentityVerificationSwitch :
    MakerCheckerSwitch(
        key = "require_maker_checker_for_identity_verification",
        label = "Require a second person to verify an applicant's identity",
        description =
            "When on, whoever captured or submitted an application cannot verify its " +
                "identity numbers or complete the checks.",
    )

/** The switch of returning, rejecting, approving and admitting an application (ADR 0066). */
@Component
class MemberApplicationSwitch :
    MakerCheckerSwitch(
        key = "require_maker_checker_for_member_applications",
        label = "Require a second person to decide on and admit an applicant",
        description =
            "When on, whoever captured or submitted an application cannot return, reject, " +
                "approve or admit it.",
    )

/** The two decisions on an application, each with its own refusal code and switch. */
enum class ApplicationDecision(
    /** The stable code of a refusal of the captor or a submitter. */
    val refusalCode: String,
) {
    /** Verifying identity numbers and completing the checks. */
    IDENTITY(MemberErrors.VERIFIER_IS_MAKER),

    /** Return, reject, approve and admit. */
    APPLICATION(MemberErrors.CHECKER_IS_MAKER),
}

/** Whether a tenant keeps the second person on an application's decision. */
@Component
class ApplicationSecondPerson(
    private val switches: MakerCheckerSwitches,
    private val identitySwitch: IdentityVerificationSwitch,
    private val applicationSwitch: MemberApplicationSwitch,
) {
    /** Call inside the deciding act's write transaction (see [MakerCheckerSwitches]). */
    fun requiredBy(
        organisationId: UUID,
        decision: ApplicationDecision,
    ): Boolean =
        switches.requiresSecondPerson(
            organisationId,
            when (decision) {
                ApplicationDecision.IDENTITY -> identitySwitch
                ApplicationDecision.APPLICATION -> applicationSwitch
            },
        )
}
