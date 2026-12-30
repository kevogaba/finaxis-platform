package com.finaxis.platform.deposits.domain

/** The permission codes of the deposits module (`V126`), one set for each family. */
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
}
