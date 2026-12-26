package com.finaxis.platform.shares.application

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import org.springframework.stereotype.Component

/**
 * The declared switch (ADR 0066) of one shares [act], on unless its tenant turned it off. It is not
 * in the module's base package: Modulith proxies the beans there, and a proxy has no [key].
 */
open class ShareApprovalSwitch(
    /** The act whose second person this switch keeps. */
    val act: ShareApprovalAct,
    key: String,
    label: String,
    description: String,
) : MakerCheckerSwitch(key, label, description)

/** The switch of the approval of a share product's terms. */
@Component
class ShareProductSwitch :
    ShareApprovalSwitch(
        act = ShareApprovalAct.PRODUCT_TERMS,
        key = "require_maker_checker_for_share_products",
        label = "Require maker-checker for share products",
        description =
            "When on, the person who proposed a share product's terms cannot approve " +
                "them. Turning it off lets them, if they may approve; each such approval " +
                "is audited as high severity.",
    )

/** The switch of the second person on the reversal of a share movement. */
@Component
class ShareReversalSwitch :
    ShareApprovalSwitch(
        act = ShareApprovalAct.MOVEMENT_REVERSAL,
        key = "require_maker_checker_for_share_reversals",
        label = "Require a second person to reverse a share movement",
        description =
            "When on, a reversal is a request that a second person approves. When off, one " +
                "person who may reverse does it at once, audited as high severity. Either " +
                "way the person who posted the movement cannot reverse it.",
    )

/** The switch of the approval of a share transfer. */
@Component
class ShareTransferSwitch :
    ShareApprovalSwitch(
        act = ShareApprovalAct.TRANSFER,
        key = "require_maker_checker_for_share_transfers",
        label = "Require a second person to approve a share transfer",
        description =
            "When on, the person who asked for a transfer cannot approve it. When off, " +
                "they may if they hold the approval permission, and the approval is " +
                "audited as high severity. Either way the approval names the committee's " +
                "minute.",
    )

/** The switch of the approval of an offset of shares against a loan. */
@Component
class ShareOffsetSwitch :
    ShareApprovalSwitch(
        act = ShareApprovalAct.OFFSET,
        key = "require_maker_checker_for_share_offsets",
        label = "Require a second person to approve a share offset",
        description =
            "When on, the person who asked to pay a loan with a member's shares cannot " +
                "approve it. When off, they may if they hold the approval permission, " +
                "and the approval is audited as high severity.",
    )

/** The switch of the approval of a dividend, and of its reversal. */
@Component
class DividendSwitch :
    ShareApprovalSwitch(
        act = ShareApprovalAct.DIVIDEND,
        key = "require_maker_checker_for_dividends",
        label = "Require a second person to approve a dividend",
        description =
            "When on, a person who declared or submitted a dividend cannot approve or " +
                "reverse it. When off, they may approve it if they hold the approval " +
                "permission, and the approval is audited as high severity.",
    )
