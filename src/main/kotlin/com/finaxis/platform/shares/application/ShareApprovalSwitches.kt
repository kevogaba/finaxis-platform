package com.finaxis.platform.shares.application

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import org.springframework.stereotype.Component

/**
 * The declared switch (ADR 0065) of one shares [act], on unless its tenant turned it off. It is not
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
