package com.finaxis.platform.lending.domain

/** The permission codes of the module that code checks (`V138`, `V139`). */
object LendingPermissions {
    /** Read the approval policies and their versions. */
    const val POLICY_VIEW = "loan_policy.view"

    /** Propose a version of a policy, and withdraw one's own. */
    const val POLICY_PROPOSE = "loan_policy.propose"

    /** Approve or reject a version another person proposed. */
    const val POLICY_APPROVE = "loan_policy.approve"

    /** Read the insider register. */
    const val INSIDER_VIEW = "loan_insider.view"

    /** Propose an entry of the register or its end, and withdraw it. */
    const val INSIDER_PROPOSE = "loan_insider.propose"

    /** Approve or reject an entry, or its end, that another person proposed. */
    const val INSIDER_APPROVE = "loan_insider.approve"

    /** Read the core capital figures. */
    const val CORE_CAPITAL_VIEW = "core_capital.view"

    /** State a core capital figure, and withdraw one's own. */
    const val CORE_CAPITAL_PROPOSE = "core_capital.propose"

    /** Approve or reject a figure another person stated. */
    const val CORE_CAPITAL_APPROVE = "core_capital.approve"

    /** Read the loan products and the versions of their terms. */
    const val PRODUCT_VIEW = "loan_product.view"

    /** Create a product, propose its terms, and withdraw one's own proposal. */
    const val PRODUCT_PROPOSE = "loan_product.propose"

    /** Approve or reject terms another person proposed. */
    const val PRODUCT_APPROVE = "loan_product.approve"

    /** Recommend an application at a `RECOMMENDATION` stage. */
    const val LOAN_RECOMMEND = "loan.recommend"

    /** Decide on an application at an `APPROVAL` stage, up to one's own limit. */
    const val LOAN_APPROVE = "loan.approve"

    /** Decide on an application at a `COMMITTEE` stage. */
    const val LOAN_COMMITTEE_APPROVE = "loan.committee_approve"

    /** Decide on an application at a `BOARD` stage. */
    const val LOAN_BOARD_APPROVE = "loan.board_approve"

    /** Hold and release a loan's payout (#612). */
    const val LOAN_DISBURSE = "loan.disburse"
}
