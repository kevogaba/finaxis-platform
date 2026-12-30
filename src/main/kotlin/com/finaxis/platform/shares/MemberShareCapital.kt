package com.finaxis.platform.shares

import java.math.BigDecimal
import java.util.UUID

/**
 * What a member has paid for shares, for a module that asks before it lends (#608, ADR 0069 N5).
 * It writes nothing, holds nothing and checks no permission: the caller authorised its own act.
 */
fun interface MemberShareCapital {
    /** What [memberId] has paid for shares of every product in [currencyCode]; zero for none. */
    fun of(
        organisationId: UUID,
        memberId: UUID,
        currencyCode: String,
    ): BigDecimal
}
