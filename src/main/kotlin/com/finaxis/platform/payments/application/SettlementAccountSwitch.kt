package com.finaxis.platform.payments.application

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import org.springframework.stereotype.Component

/**
 * The switch (ADR 0066) of the approval of a settlement account, on unless its tenant turned it
 * off. It is not in the module's base package: Modulith proxies the beans there, and a proxy has
 * no key.
 */
@Component
class SettlementAccountSwitch :
    MakerCheckerSwitch(
        key = "require_maker_checker_for_settlement_accounts",
        label = "Require a second person to approve a settlement account",
        description =
            "When on, the person who proposed a settlement account cannot approve it. When " +
                "off, they may if they hold the approval permission, and the approval is " +
                "audited as high severity.",
    )
