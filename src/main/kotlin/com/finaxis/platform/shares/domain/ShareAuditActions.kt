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

    /** A member paid for shares. */
    const val CONTRIBUTE = "share_movement.contribute"

    /** A movement was reversed. */
    const val MOVEMENT_REVERSE = "share_movement.reverse"

    /** A reversal was asked for. */
    const val REVERSAL_REQUEST = "share_reversal.request"

    /** A reversal was approved, or an approval was refused. */
    const val REVERSAL_APPROVE = "share_reversal.approve"

    /** A reversal was rejected, or a rejection was refused. */
    const val REVERSAL_REJECT = "share_reversal.reject"

    /** A reversal request was withdrawn, or a withdrawal was refused. */
    const val REVERSAL_WITHDRAW = "share_reversal.withdraw"
}
