package com.finaxis.platform.accounting

import java.util.UUID

/**
 * Accounting-owned read port for the tenant's choice of close control (#379, ADR 0048 decision 2),
 * implemented by the lifecycle module, which owns tenant settings and the organisation row they
 * serialise on.
 *
 * Boolean-only, as [AccountingTenantLookup] is: accounting never sees a setting key or value, so
 * how a tenant records the choice can change without accounting noticing.
 */
interface AccountingCloseControls {
    /**
     * Whether a period of [organisationId] closes only through an approved close request.
     *
     * Read under the organisation row's shared lock, which the setting's writer conflicts with, so
     * the answer cannot be replaced before the caller's transaction ends. Requires an active
     * transaction, and is called while the caller holds the period's exclusive lock: the period,
     * then the organisation, never the reverse (ADR 0048 decision 7).
     */
    fun periodCloseRequiresSecondActor(organisationId: UUID): Boolean
}
