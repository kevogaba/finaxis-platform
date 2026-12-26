package com.finaxis.platform.shares.domain

/** The permission codes of the shares module (`V101`). */
object SharePermissions {
    /** Read share products and their versions. */
    const val PRODUCT_VIEW = "share_product.view"

    /** Create a product, propose its terms, and withdraw one's own proposal. */
    const val PRODUCT_PROPOSE = "share_product.propose"

    /** Approve or reject terms another person proposed. */
    const val PRODUCT_APPROVE = "share_product.approve"
}
