package com.finaxis.platform.member.application.change

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import org.springframework.stereotype.Component
import java.util.UUID

/** The switch of the decision on a change to a member (ADR 0066). */
@Component
class MemberChangeSwitch :
    MakerCheckerSwitch(
        key = "require_maker_checker_for_member_changes",
        label = "Require a second person to approve changes to a member",
        description =
            "When on, whoever proposed a change to an admitted member cannot approve or " +
                "reject it. SASRA 12.a asks for two people on every change to a member's " +
                "details: turn this off only if your regulator allows it.",
    )

/** Whether a tenant keeps the second person on a change to a member. */
@Component
class MemberChangeSecondPerson(
    private val switches: MakerCheckerSwitches,
    private val memberChangeSwitch: MemberChangeSwitch,
) {
    /** Call inside the deciding act's write transaction (see [MakerCheckerSwitches]). */
    fun requiredBy(organisationId: UUID): Boolean =
        switches.requiresSecondPerson(organisationId, memberChangeSwitch)
}
