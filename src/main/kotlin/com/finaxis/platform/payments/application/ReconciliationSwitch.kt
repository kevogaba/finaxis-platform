package com.finaxis.platform.payments.application

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import org.springframework.stereotype.Component

/** The switch (ADR 0066) of who may settle an exception (#579), on unless turned off. */
@Component
class ReconciliationSwitch :
    MakerCheckerSwitch(
        key = "require_maker_checker_for_payment_exceptions",
        label = "Require an independent person to settle payment exceptions",
        description =
            "When on, nobody who had a part in a payment, or posted to the account since it was " +
                "last reconciled, settles a difference between its statement and the books. When " +
                "off, they may if they hold the permission, and it is audited as high severity. " +
                "Turning it off departs from SASRA's rule that whoever reconciles an account is " +
                "independent of its transactions.",
    )
