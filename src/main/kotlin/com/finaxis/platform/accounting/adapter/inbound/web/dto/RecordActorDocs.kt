package com.finaxis.platform.accounting.adapter.inbound.web.dto

/** What `created_by` says on an accounting record. */
internal const val CREATED_BY =
    "Who created the record. Null when they are not a member of the organisation."

/** What `submitted_by` says on an accounting record. */
internal const val SUBMITTED_BY =
    "Who submitted the record last. Null when nobody has, or they are not a member."

/** What `approved_by` says on an accounting record. */
internal const val APPROVED_BY =
    "Who approved the record. Null when nobody has, or they are not a member."
