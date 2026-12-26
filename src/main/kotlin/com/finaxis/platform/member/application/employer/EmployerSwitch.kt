package com.finaxis.platform.member.application.employer

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import org.springframework.stereotype.Component
import java.util.UUID

/** The switch of the decision on an employer (ADR 0066). */
@Component
class EmployerSwitch :
    MakerCheckerSwitch(
        key = "require_maker_checker_for_employers",
        label = "Require a second person to approve employer changes",
        description =
            "When on, whoever proposed registering, changing, deactivating or " +
                "reactivating an employer cannot approve or reject it.",
    )

/** Whether a tenant keeps the second person on an employer. */
@Component
class EmployerSecondPerson(
    private val switches: MakerCheckerSwitches,
    private val employerSwitch: EmployerSwitch,
) {
    /** Call inside the deciding act's write transaction (see [MakerCheckerSwitches]). */
    fun requiredBy(organisationId: UUID): Boolean =
        switches.requiresSecondPerson(organisationId, employerSwitch)
}
