package com.finaxis.platform.payments.application

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import org.springframework.stereotype.Component

/** The switch (ADR 0066) of the approval that undoes a receipt (#573), on unless turned off. */
@Component
class ReceiptReversalSwitch :
    MakerCheckerSwitch(
        key = "require_maker_checker_for_receipt_reversals",
        label = "Require a second person to undo a receipt",
        description =
            "When on, the person who asked to undo a receipt cannot approve it. When off, they " +
                "may if they hold the approval permission, and the approval is audited as high " +
                "severity. Nobody ever undoes a receipt they recorded themselves.",
    )
