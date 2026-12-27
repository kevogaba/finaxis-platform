package com.finaxis.platform.member

import java.util.UUID

/**
 * Finds the member a payer named by number (#579). It asks no permission; the product authorises
 * its own act. Only the whole number is compared, and it tells whose it is and nothing else.
 */
fun interface MemberNumberLookup {
    /** The admitted member whose number is exactly [memberNumber], or null. */
    fun withNumber(
        organisationId: UUID,
        memberNumber: String,
    ): UUID?
}
