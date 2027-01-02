package com.finaxis.platform.creditrisk

import java.time.LocalDate
import java.util.UUID

/** What credit risk needs to know of a tenant, implemented where the organisation lives. */
fun interface CreditRiskTenantLookup {
    /** The current business date of [organisationId], or null when it has none. */
    fun currentBusinessDate(organisationId: UUID): LocalDate?
}
