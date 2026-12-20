package com.finaxis.platform.regulatory.application.resolution

import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * The port that answers which pack a tenant is bound to on a date (#510, decision G; ADR 0060 W3
 * step 1). It is internal to `regulatory`: `RegulatoryPolicy` is the only caller, and #512
 * implements this port over its `organisation_regulatory_binding` table.
 */
interface TenantPackBindingLookup {
    /** The pack bound to [organisationId] on [businessDate] (ACTIVE or ENDED binding), or null. */
    fun boundPackId(
        organisationId: UUID,
        businessDate: LocalDate,
    ): UUID?
}

/**
 * The placeholder binding lookup until #512 adds the table and its implementation (#510, decision
 * G). It reports no binding for any tenant, so `RegulatoryPolicy.forTenant` refuses with
 * `regulatory.binding_missing`. #512 deletes this class: while it exists beside a second
 * [TenantPackBindingLookup] bean, the context fails to start, which forces the deletion.
 */
@Component
class UnboundTenantPackBindingLookup : TenantPackBindingLookup {
    override fun boundPackId(
        organisationId: UUID,
        businessDate: LocalDate,
    ): UUID? = null
}
