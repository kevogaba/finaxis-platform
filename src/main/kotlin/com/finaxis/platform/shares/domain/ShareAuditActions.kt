package com.finaxis.platform.shares.domain

/** The audit actions of the shares module, one per business act (ADR 0064). */
object ShareAuditActions {
    /** A share product was created. */
    const val PRODUCT_CREATE = "share_product.create"

    /** A version of a product's terms was proposed. */
    const val PRODUCT_PROPOSE = "share_product.propose"

    /** A version was approved, or an approval was refused. */
    const val PRODUCT_APPROVE = "share_product.approve"

    /** A version was rejected, or a rejection was refused. */
    const val PRODUCT_REJECT = "share_product.reject"

    /** A version was withdrawn, or a withdrawal was refused. */
    const val PRODUCT_WITHDRAW = "share_product.withdraw"
}
