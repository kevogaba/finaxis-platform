package com.finaxis.platform.shares.domain

/** The permission codes of the shares module (`V101` to `V103`). */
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

    /** Ask for a transfer of shares, and withdraw one's own request. */
    const val TRANSFER_REQUEST = "share_transfer.request"

    /** Approve or reject a transfer. */
    const val TRANSFER_APPROVE = "share_transfer.approve"
}
