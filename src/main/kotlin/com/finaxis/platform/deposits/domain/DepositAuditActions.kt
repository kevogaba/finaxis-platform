package com.finaxis.platform.deposits.domain

/**
 * The audit actions of the deposits module, one per business act (ADR 0068). Both families share
 * them; each row states its family.
 */
object DepositAuditActions {
    /** A product was created. */
    const val PRODUCT_CREATE = "deposit_product.create"

    /** A version of a product's terms was proposed. */
    const val PRODUCT_PROPOSE = "deposit_product.propose"

    /** A version was approved, or an approval was refused. */
    const val PRODUCT_APPROVE = "deposit_product.approve"

    /** A version was rejected, or a rejection was refused. */
    const val PRODUCT_REJECT = "deposit_product.reject"

    /** A version was withdrawn, or a withdrawal was refused. */
    const val PRODUCT_WITHDRAW = "deposit_product.withdraw"
}
