package com.finaxis.platform.lifecycle.application.dayend

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import org.springframework.stereotype.Component

/** The switch of the decision on an override of an unsettled day (ADR 0066, #582). */
@Component
class EndOfDayOverrideSwitch :
    MakerCheckerSwitch(
        key = "require_maker_checker_for_end_of_day_overrides",
        label = "Require a second person to authorise ending an unsettled day",
        description =
            "When on, whoever asked to end a day whose checks fail cannot authorise it, and " +
                "whoever authorised it cannot be the one who ends the day.",
    )
