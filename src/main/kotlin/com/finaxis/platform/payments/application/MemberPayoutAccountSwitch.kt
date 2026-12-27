package com.finaxis.platform.payments.application

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import org.springframework.stereotype.Component

/** The switch (ADR 0066) of a member's payout details (#572), on unless turned off. */
@Component
class MemberPayoutAccountSwitch :
    MakerCheckerSwitch(
        key = "require_maker_checker_for_member_payout_accounts",
        label = "Require a second person to approve where a member is paid",
        description =
            "When on, the person who proposed the bank or mobile-money account of a member " +
                "cannot approve it. When off, they may if they hold the approval permission, " +
                "and the approval is audited as high severity.",
    )
