package com.finaxis.platform.lifecycle.domain

/** The permission codes of the maker-checker switch requests (ADR 0066). */
object MakerCheckerSwitchPermissions {
    /** Request, approve, reject and withdraw turning a switch off. */
    const val DISABLE = "maker_checker_switch.disable"

    /** Read the requests. */
    const val VIEW = "settings.view"
}
