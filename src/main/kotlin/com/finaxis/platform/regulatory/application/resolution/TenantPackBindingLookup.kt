package com.finaxis.platform.regulatory.application.resolution

import java.time.LocalDate
import java.util.UUID

/**
 * The port that answers which pack a tenant is bound to on a date (#510, decision G; ADR 0060 W3
 * step 1). It is internal to `regulatory`: `RegulatoryPolicy` is the only caller. It is
 * implemented by `JooqTenantPackBindingLookup` over `organisation_regulatory_binding` (#512).
 */
interface TenantPackBindingLookup {
    /** The pack bound to [organisationId] on [businessDate] (ACTIVE or ENDED binding), or null. */
    fun boundPackId(
        organisationId: UUID,
        businessDate: LocalDate,
    ): UUID?
}
