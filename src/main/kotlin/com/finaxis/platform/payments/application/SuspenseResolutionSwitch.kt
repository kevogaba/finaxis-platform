package com.finaxis.platform.payments.application

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import org.springframework.stereotype.Component

/** The switch (ADR 0066) of the approval that settles suspense (#577), on unless turned off. */
@Component
class SuspenseResolutionSwitch :
    MakerCheckerSwitch(
        key = "require_maker_checker_for_suspense_resolutions",
        label = "Require a second person to settle unidentified money",
        description =
            "When on, the person who says whose unidentified money it is, or that it was sent " +
                "back, cannot approve that. When off, they may if they hold the approval " +
                "permission, and the approval is audited as high severity.",
    )
