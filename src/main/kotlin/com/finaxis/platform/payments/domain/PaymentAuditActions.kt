package com.finaxis.platform.payments.domain

/** The audit actions of the payments module, one per business act (ADR 0067). */
object PaymentAuditActions {
    /** A file profile was created. */
    const val PROFILE_CREATE = "file_profile.create"

    /** A file profile was retired. */
    const val PROFILE_RETIRE = "file_profile.retire"

    /** A settlement account was proposed. */
    const val SETTLEMENT_PROPOSE = "settlement_account.propose"

    /** A settlement account was approved, or an approval was refused. */
    const val SETTLEMENT_APPROVE = "settlement_account.approve"

    /** A settlement account was rejected, or a rejection was refused. */
    const val SETTLEMENT_REJECT = "settlement_account.reject"

    /** A settlement account was withdrawn, or a withdrawal was refused. */
    const val SETTLEMENT_WITHDRAW = "settlement_account.withdraw"

    /** The settings of an approved settlement account were edited. */
    const val SETTLEMENT_UPDATE = "settlement_account.update"

    /** A settlement account was closed. */
    const val SETTLEMENT_CLOSE = "settlement_account.close"
}
