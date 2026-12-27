package com.finaxis.platform.payments.application

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import org.springframework.stereotype.Component

/** The switch (ADR 0066) of the approval of a cash transfer (#570), on unless turned off. */
@Component
class CashTransferSwitch :
    MakerCheckerSwitch(
        key = "require_maker_checker_for_cash_transfers",
        label = "Require a second person to approve a cash transfer",
        description =
            "When on, the person who asked to move cash between tills and the vault cannot " +
                "approve it. When off, they may if they hold the approval permission, and the " +
                "approval is audited as high severity.",
    )
