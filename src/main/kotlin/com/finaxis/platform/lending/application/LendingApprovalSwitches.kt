package com.finaxis.platform.lending.application

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import org.springframework.stereotype.Component

/**
 * The declared switch (ADR 0066) of one [act] of the lending set-up, on unless its tenant turned
 * it off. It is not in the module's base package: Modulith proxies the beans there, and a proxy
 * has no [key].
 */
open class LendingApprovalSwitch(
    /** The act whose second person this switch keeps. */
    val act: LendingApprovalAct,
    key: String,
    label: String,
    description: String,
) : MakerCheckerSwitch(key, label, description)

/** The switch of the approval policies. */
@Component
class LoanPolicySwitch :
    LendingApprovalSwitch(
        act = LendingApprovalAct.POLICY,
        key = "require_maker_checker_for_loan_policies",
        label = "Require maker-checker for loan approval policies",
        description =
            "When on, the person who proposed who approves which loans cannot approve it. " +
                "Turning it off lets them, if they may approve; each such approval is audited " +
                "as high severity, and SASRA expects a second person.",
    )

/** The switch of the loan products. */
@Component
class LoanProductSwitch :
    LendingApprovalSwitch(
        act = LendingApprovalAct.PRODUCT,
        key = "require_maker_checker_for_loan_products",
        label = "Require maker-checker for loan products",
        description =
            "When on, the person who proposed the terms of a loan product cannot approve them. " +
                "Turning it off lets them, if they may approve; each such approval is audited " +
                "as high severity, and SASRA expects a second person.",
    )

/** The switch of the insider register. */
@Component
class LoanInsiderSwitch :
    LendingApprovalSwitch(
        act = LendingApprovalAct.INSIDER,
        key = "require_maker_checker_for_loan_insiders",
        label = "Require maker-checker for the insider register",
        description =
            "When on, the person who proposed an entry of the insider register, or its end, " +
                "cannot approve it. Turning it off lets them, if they may approve; each such " +
                "approval is audited as high severity. The register decides which loans need " +
                "the board, so SASRA expects a second person.",
    )

/** The switch of the core capital figures. */
@Component
class CoreCapitalSwitch :
    LendingApprovalSwitch(
        act = LendingApprovalAct.CORE_CAPITAL,
        key = "require_maker_checker_for_core_capital",
        label = "Require maker-checker for core capital figures",
        description =
            "When on, the person who stated the core capital cannot approve it. Turning it off " +
                "lets them, if they may approve; each such approval is audited as high " +
                "severity. The figure limits what one member may borrow, so SASRA expects a " +
                "second person.",
    )

/** The switch of the waivers. */
@Component
class LoanWaiverSwitch :
    LendingApprovalSwitch(
        act = LendingApprovalAct.WAIVER,
        key = "require_maker_checker_for_loan_waivers",
        label = "Require maker-checker for loan waivers",
        description =
            "When on, the person who asked to waive a penalty, a charge or interest of a loan " +
                "cannot approve it. Turning it off lets them, if they may approve and have a " +
                "limit for it; each such approval is audited as high severity. A waiver is " +
                "income the society gives up, so SASRA expects a second person.",
    )
