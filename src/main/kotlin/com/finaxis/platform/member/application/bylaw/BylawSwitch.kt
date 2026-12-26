package com.finaxis.platform.member.application.bylaw

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import org.springframework.stereotype.Component
import java.util.UUID

/** The switch of the decision on by-laws (ADR 0066). */
@Component
class BylawSwitch :
    MakerCheckerSwitch(
        key = "require_maker_checker_for_bylaws",
        label = "Require a second person to approve by-laws",
        description =
            "When on, whoever proposed a by-law version cannot approve or reject it.",
    )

/** Whether a tenant keeps the second person on by-laws. */
@Component
class BylawSecondPerson(
    private val switches: MakerCheckerSwitches,
    private val bylawSwitch: BylawSwitch,
) {
    /** Call inside the deciding act's write transaction (see [MakerCheckerSwitches]). */
    fun requiredBy(organisationId: UUID): Boolean =
        switches.requiresSecondPerson(organisationId, bylawSwitch)
}
