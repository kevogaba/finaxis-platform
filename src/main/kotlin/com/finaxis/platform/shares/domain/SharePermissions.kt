package com.finaxis.platform.shares.domain

/** The permission codes of the shares module (`V101` to `V106`). */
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

    /** Ask to set shares off against a loan, and withdraw one's own request. */
    const val OFFSET_REQUEST = "share_offset.request"

    /** Approve or reject an offset. */
    const val OFFSET_APPROVE = "share_offset.approve"

    /** Read dividends and what each account earns. */
    const val DIVIDEND_VIEW = "dividend.view"

    /** Declare a dividend, set its rates, compute it and cancel a draft. */
    const val DIVIDEND_PREPARE = "dividend.prepare"

    /** Approve a dividend, return it for a correction, and reverse it. */
    const val DIVIDEND_APPROVE = "dividend.approve"
}
