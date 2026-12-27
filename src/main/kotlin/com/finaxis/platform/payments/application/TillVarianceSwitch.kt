package com.finaxis.platform.payments.application

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import org.springframework.stereotype.Component

/** The switch (ADR 0066) of the approval of a till's excess or shortage (#574), on by default. */
@Component
class TillVarianceSwitch :
    MakerCheckerSwitch(
        key = "require_maker_checker_for_till_variances",
        label = "Require a second person for a till's excess or shortage",
        description =
            "When on, a person cannot approve the excess or shortage of the till they hold. " +
                "When off, they may if they supervise tills, and the approval is audited as " +
                "high severity.",
    )
