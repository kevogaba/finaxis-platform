package com.finaxis.platform.member

import java.util.UUID

/** The tenant's functional currency, implemented where the organisation lives. */
fun interface MemberFunctionalCurrencyLookup {
    /** The ISO 4217 code of [organisationId], or null when the tenant is unknown. */
    fun functionalCurrency(organisationId: UUID): String?
}
