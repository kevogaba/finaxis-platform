package com.finaxis.platform.lifecycle.domain

/** The audit actions of the overrides (#582). */
object EndOfDayAuditActions {
    /** The `resource_type` of the rows. */
    const val RESOURCE = "BUSINESS_DATE_OVERRIDE"

    /** Somebody asked to end a day whose checks fail. */
    const val REQUEST = "business_date.override_request"

    /** The act `business_date.override` guards. */
    const val APPROVE = "business_date.override_approve"

    /** The second person's refusal. */
    const val REJECT = "business_date.override_reject"

    /** The person who asked took it back. */
    const val WITHDRAW = "business_date.override_withdraw"
}
