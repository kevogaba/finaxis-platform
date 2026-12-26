package com.finaxis.platform.member.application.status

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import org.springframework.stereotype.Component
import java.util.UUID

/** The switch of a suspension, its lifting and a reactivation (ADR 0065). */
@Component
class MemberStatusSwitch :
    MakerCheckerSwitch(
        key = "require_maker_checker_for_member_status",
        label = "Require a second person to change a member's status",
        description =
            "When on, whoever asked to suspend, lift or reactivate a member cannot approve or " +
                "reject it.",
    )

/** Whether a tenant keeps the second person on a member's status changes. */
@Component
class MemberStatusSecondPerson(
    private val switches: MakerCheckerSwitches,
    private val statusSwitch: MemberStatusSwitch,
) {
    /** Call inside the deciding act's write transaction (see [MakerCheckerSwitches]). */
    fun requiredBy(organisationId: UUID): Boolean =
        switches.requiresSecondPerson(organisationId, statusSwitch)
}
