package com.finaxis.platform.member.application.exit

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import org.springframework.stereotype.Component
import java.util.UUID

/** The switch of the cancellation of an exit that has taken effect (ADR 0065, decision 46). */
@Component
class MemberExitCancellationSwitch :
    MakerCheckerSwitch(
        key = "require_maker_checker_for_member_exit_cancellation",
        label = "Require a second person to cancel an exit that has taken effect",
        description =
            "When on, whoever asked to cancel a member's exit on or after its effective date " +
                "cannot approve or reject that cancellation.",
    )

/** Whether a tenant keeps the second person on a late cancellation. */
@Component
class MemberExitSecondPerson(
    private val switches: MakerCheckerSwitches,
    private val cancellationSwitch: MemberExitCancellationSwitch,
) {
    /** Call inside the deciding act's write transaction (see [MakerCheckerSwitches]). */
    fun requiredBy(organisationId: UUID): Boolean =
        switches.requiresSecondPerson(organisationId, cancellationSwitch)
}
