package com.finaxis.platform.lifecycle.domain

/** The permission codes of the overrides of an unsettled day (#582). */
object EndOfDayPermissions {
    /** Authorise or refuse an override. */
    const val OVERRIDE = "business_date.override"

    /** Ask for an override, or take one's own back: whoever may start close of business. */
    const val REQUEST = "cob.start"

    /** Read the overrides. */
    const val VIEW = "business_date.view"
}
