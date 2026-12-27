package com.finaxis.platform.payments.domain

/** The permission codes of the payments module (`V113`). */
object PaymentPermissions {
    /** Read settlement accounts and file profiles. */
    const val SETTLEMENT_VIEW = "settlement_account.view"

    /** Propose a settlement account, withdraw one's own, and edit an approved one's settings. */
    const val SETTLEMENT_PROPOSE = "settlement_account.propose"

    /** Approve or reject a settlement account, and close one. */
    const val SETTLEMENT_APPROVE = "settlement_account.approve"

    /** Create and retire file profiles. */
    const val PROFILE_MANAGE = "file_profile.manage"
}
