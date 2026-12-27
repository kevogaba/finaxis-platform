package com.finaxis.platform.payments

import java.util.UUID

/** What payments needs to know of a tenant, implemented where the organisation lives. */
interface PaymentTenantLookup {
    /** The ISO 4217 code of [organisationId], or null when the tenant is unknown. */
    fun functionalCurrency(organisationId: UUID): String?

    /**
     * Whether [branchId] is `ACTIVE`, null when the tenant has no such branch. The branch row is
     * held `FOR SHARE` until the caller's transaction ends, so that a suspension waits for it.
     * Requires a transaction.
     */
    fun lockBranchIsActive(
        organisationId: UUID,
        branchId: UUID,
    ): Boolean?
}
