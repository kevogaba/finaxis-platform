package com.finaxis.platform.lifecycle.domain

/** The audit actions of the maker-checker switch requests (ADR 0066). */
object MakerCheckerSwitchAuditActions {
    /** The `resource_type` of the rows. */
    const val RESOURCE = "MAKER_CHECKER_SWITCH_REQUEST"

    /** A request to turn a switch off. */
    const val REQUEST = "maker_checker_switch.request"

    /** The second person's approval, which turns it off. */
    const val APPROVE = "maker_checker_switch.approve"

    /** The second person's refusal. */
    const val REJECT = "maker_checker_switch.reject"

    /** The requester taking it back. */
    const val WITHDRAW = "maker_checker_switch.withdraw"
}
