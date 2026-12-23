package com.finaxis.platform.member

import java.util.UUID

/** The member-number format in force for a tenant, implemented where tenant settings live. */
fun interface MemberNumberFormatLookup {
    /**
     * The format of [organisationId] for a member whose home branch is [homeBranchId]. The branch
     * code is set only when the tenant includes it.
     */
    fun formatFor(
        organisationId: UUID,
        homeBranchId: UUID,
    ): MemberNumberFormat
}
