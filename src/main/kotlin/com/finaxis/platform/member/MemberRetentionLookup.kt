package com.finaxis.platform.member

import java.util.UUID

/** How long a tenant keeps a former member's personal data, implemented where settings live. */
fun interface MemberRetentionLookup {
    /** The years after exit, or null when the tenant has stated none. */
    fun exitedMemberRetentionYears(organisationId: UUID): Int?
}
