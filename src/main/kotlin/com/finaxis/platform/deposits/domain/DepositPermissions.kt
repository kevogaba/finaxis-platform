package com.finaxis.platform.deposits.domain

/** The permission codes of the module (`V126` to `V136`), one set for each family. */
object DepositPermissions {
    /** Read BOSA products and their versions. */
    const val BOSA_PRODUCT_VIEW = "bosa_product.view"

    /** Create a BOSA product, propose its terms, and withdraw one's own proposal. */
    const val BOSA_PRODUCT_PROPOSE = "bosa_product.propose"

    /** Approve or reject BOSA terms another person proposed. */
    const val BOSA_PRODUCT_APPROVE = "bosa_product.approve"

    /** Read savings products and their versions. */
    const val SAVINGS_PRODUCT_VIEW = "savings_product.view"

    /** Create a savings product, propose its terms, and withdraw one's own proposal. */
    const val SAVINGS_PRODUCT_PROPOSE = "savings_product.propose"

    /** Approve or reject savings terms another person proposed. */
    const val SAVINGS_PRODUCT_APPROVE = "savings_product.approve"

    /** Read BOSA accounts and what moved them. */
    const val BOSA_DEPOSIT_VIEW = "bosa_deposit.view"

    /** Open a BOSA account, change it, and ask for an act a second person approves. */
    const val BOSA_DEPOSIT_MAINTAIN = "bosa_deposit.maintain"

    /** Approve or reject an act on a BOSA account. */
    const val BOSA_DEPOSIT_APPROVE = "bosa_deposit.approve"

    /** Read savings accounts and what moved them. */
    const val SAVINGS_VIEW = "savings.view"

    /** Open a savings account, change it, and ask for an act a second person approves. */
    const val SAVINGS_MAINTAIN = "savings.maintain"

    /** Approve or reject an act on a savings account. */
    const val SAVINGS_APPROVE = "savings.approve"

    /** Move money between savings accounts, or from one into BOSA deposits. */
    const val SAVINGS_TRANSFER = "savings.transfer"

    /** Pay savings out to their member, or record that they gave notice of a withdrawal. */
    const val SAVINGS_WITHDRAW = "savings.withdraw"

    /** Declare the yearly interest on BOSA deposits, withdraw it and attach the minute. */
    const val BOSA_INTEREST_PREPARE = "bosa_interest.prepare"

    /** Approve or reject that interest, have it paid, and take it back before anyone is paid. */
    const val BOSA_INTEREST_APPROVE = "bosa_interest.approve"

    /** Tell the members of unclaimed savings, and propose what becomes of the money. */
    const val UNCLAIMED_ASSET_MANAGE = "unclaimed_asset.manage"

    /** Approve or reject that unclaimed savings leave their account. */
    const val UNCLAIMED_ASSET_APPROVE = "unclaimed_asset.approve"

    /** Ask for a loan to be paid from BOSA deposits, and decide on it. */
    const val BOSA_DEPOSIT_OFFSET = "bosa_deposit.offset"

    /** Ask for a loan to be paid from savings, and decide on it. */
    const val SAVINGS_OFFSET = "savings.offset"
}
