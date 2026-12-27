package com.finaxis.platform.payments.application

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import org.springframework.stereotype.Component

/** The switch (ADR 0066) of who stays unpaid when an employer pays less (#581), on by default. */
@Component
class CheckoffShortfallSwitch :
    MakerCheckerSwitch(
        key = "require_maker_checker_for_checkoff_shortfalls",
        label = "Require a second person to approve who an employer's payment leaves unpaid",
        description =
            "When on, the person who marked who stays unpaid because an employer paid less than " +
                "its file says cannot approve it. When off, they may if they hold the approval " +
                "permission, and the approval is audited as high severity. Turning it off " +
                "departs from the separation of duties that SASRA guideline 12.a asks for.",
    )
