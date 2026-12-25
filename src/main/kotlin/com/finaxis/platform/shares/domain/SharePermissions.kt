package com.finaxis.platform.shares.domain

/** The permission codes of the shares module (`V101`, `V102`). */
object SharePermissions {
    /** Read share products and their versions. */
    const val PRODUCT_VIEW = "share_product.view"

    /** Create a product, propose its terms, and withdraw one's own proposal. */
    const val PRODUCT_PROPOSE = "share_product.propose"

    /** Approve or reject terms another person proposed. */
    const val PRODUCT_APPROVE = "share_product.approve"

    /** Read share accounts, their movements and their reversals, by branch. */
    const val ACCOUNT_VIEW = "share_account.view"

    /** Record a member's payment for shares. */
    const val MOVEMENT_POST = "share_movement.post"

    /** Ask for a reversal, and decide one another person asked for. */
    const val MOVEMENT_REVERSE = "share_movement.reverse"
}
