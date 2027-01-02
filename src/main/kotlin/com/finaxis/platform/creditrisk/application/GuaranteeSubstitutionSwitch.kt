package com.finaxis.platform.creditrisk.application

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import org.springframework.stereotype.Component

/**
 * The second person on a change of guarantor (ADR 0070 N11), off unless the tenant turned it on.
 * It is not in the module's base package: Modulith proxies the beans there, and a proxy has no
 * `key`.
 */
@Component
class GuaranteeSubstitutionSwitch :
    MakerCheckerSwitch(
        key = "require_maker_checker_for_guarantee_substitutions",
        label = "Require maker-checker for changes of guarantor",
        description =
            "When on, the person who proposed that one guarantor takes the place of another " +
                "cannot approve it. It is off until you turn it on; while it is off, each " +
                "approval of one's own proposal is audited as high severity.",
        onByDefault = false,
    )
