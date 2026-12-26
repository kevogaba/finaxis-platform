package com.finaxis.platform.member.application.acknowledgement

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import org.springframework.stereotype.Component

/** Whether a second person confirms a signed guarantor form (owner decision 47, ADR 0066). */
@Component
class GuarantorFormSwitch :
    MakerCheckerSwitch(
        key = "require_maker_checker_for_guarantor_forms",
        label = "Second person for guarantor forms",
        description = "A signed guarantor form counts only once someone else confirms it.",
    )
