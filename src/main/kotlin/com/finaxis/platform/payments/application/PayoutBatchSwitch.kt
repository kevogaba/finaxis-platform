package com.finaxis.platform.payments.application

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import org.springframework.stereotype.Component

/** The switch (ADR 0066) of the approval of a payout batch (#572), on unless turned off. */
@Component
class PayoutBatchSwitch :
    MakerCheckerSwitch(
        key = "require_maker_checker_for_payout_batches",
        label = "Require a second person to approve a payout batch",
        description =
            "When on, the person who prepared a batch of payouts cannot approve it. When off, " +
                "they may if they hold the approval permission, and the approval is audited " +
                "as high severity. Turning it off departs from the separation of duties that " +
                "SASRA guideline 12.a asks for.",
    )
