package com.finaxis.platform.deposits.application

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import org.springframework.stereotype.Component

/**
 * The declared switch (ADR 0066) of one deposit [act], on unless its tenant turned it off. It is
 * not in the module's base package: Modulith proxies the beans there, and a proxy has no [key].
 */
open class DepositApprovalSwitch(
    /** The act whose second person this switch keeps. */
    val act: DepositApprovalAct,
    key: String,
    label: String,
    description: String,
) : MakerCheckerSwitch(key, label, description)

/** The switch of the approval of a deposit product's terms, for both families. */
@Component
class DepositProductSwitch :
    DepositApprovalSwitch(
        act = DepositApprovalAct.PRODUCT_TERMS,
        key = "require_maker_checker_for_deposit_products",
        label = "Require maker-checker for deposit and savings products",
        description =
            "When on, the person who proposed a deposit or savings product's terms cannot " +
                "approve them. Turning it off lets them, if they may approve; each such " +
                "approval is audited as high severity, and SASRA expects a second person.",
    )

/** The switch of the acts on an account that a second person approves, for both families. */
@Component
class DepositAccountSwitch :
    DepositApprovalSwitch(
        act = DepositApprovalAct.ACCOUNT_REQUEST,
        key = "require_maker_checker_for_deposit_accounts",
        label = "Require maker-checker for freezing and releasing deposit accounts",
        description =
            "When on, the person who asked to freeze or release a deposit or savings account " +
                "cannot approve it. Turning it off lets them, if they may approve; each such " +
                "approval is audited as high severity, and SASRA expects a second person.",
    )

/** The switch of a legal hold and its release, for both families. */
@Component
class DepositHoldSwitch :
    DepositApprovalSwitch(
        act = DepositApprovalAct.LEGAL_HOLD,
        key = "require_maker_checker_for_deposit_holds",
        label = "Require maker-checker for legal holds on deposits",
        description =
            "When on, the person who asked to hold a member's deposits under a legal order, or " +
                "to end such a hold, cannot approve it. Turning it off lets them, if they may " +
                "approve; each such approval is audited as high severity, and SASRA expects a " +
                "second person.",
    )

/** The switch of the interest declared on BOSA deposits. */
@Component
class DepositInterestSwitch :
    DepositApprovalSwitch(
        act = DepositApprovalAct.INTEREST,
        key = "require_maker_checker_for_deposit_interest",
        label = "Require maker-checker for the yearly interest on member deposits",
        description =
            "When on, the person who declared the yearly interest on member deposits, or the " +
                "interim rate for members who leave, cannot approve it. Turning it off lets " +
                "them, if they may approve; each such approval is audited as high severity, " +
                "and SASRA expects a second person.",
    )

/** The switch of unclaimed savings that leave their account. */
@Component
class UnclaimedAssetSwitch :
    DepositApprovalSwitch(
        act = DepositApprovalAct.UNCLAIMED,
        key = "require_maker_checker_for_unclaimed_assets",
        label = "Require maker-checker for unclaimed savings",
        description =
            "When on, the person who proposed that unclaimed savings go to the authority or to " +
                "the reserve cannot approve it. Turning it off lets them, if they may approve; " +
                "each such approval is audited as high severity, and SASRA expects a second " +
                "person.",
    )

/** The switch of paying a member's loan from their deposits, for both families. */
@Component
class DepositOffsetSwitch :
    DepositApprovalSwitch(
        act = DepositApprovalAct.OFFSET,
        key = "require_maker_checker_for_deposit_offsets",
        label = "Require maker-checker for paying loans from deposits",
        description =
            "When on, the person who asked for a loan to be paid from a member's deposits or " +
                "savings cannot approve it. Turning it off lets them, if they may approve; each " +
                "such approval is audited as high severity, and departs from SASRA circular " +
                "2.d, which asks for the officers who approved each offset.",
    )
