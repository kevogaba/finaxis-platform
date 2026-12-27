package com.finaxis.platform.payments.application

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import org.springframework.stereotype.Component

/** The switch (ADR 0066) of the approval of cash above a teller's limit (#578), on by default. */
@Component
class TellerLimitSwitch :
    MakerCheckerSwitch(
        key = "require_maker_checker_for_teller_limits",
        label = "Require a second person for cash above a teller's limit",
        description =
            "When on, cash above a teller's own limit is approved by another person whose limit " +
                "covers it. When off, a teller who holds the approval permission may approve " +
                "their own, and the approval is audited as high severity. Turning it off departs " +
                "from the separation of duties that SASRA guideline 12.a asks for.",
    )
