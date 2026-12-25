package com.finaxis.platform.member

import java.util.UUID

/**
 * The account-role mapping set a tenant's member fees resolve their posting rules with (#544),
 * implemented where tenant settings live.
 */
fun interface MemberFeeMappingLookup {
    /** The set the tenant chose, or null when it chose none. */
    fun entranceFeeMappingSetId(organisationId: UUID): UUID?
}
