package com.finaxis.platform.lending

import java.time.LocalDate
import java.util.UUID

/** What lending needs to know of a tenant, implemented where the organisation lives. */
interface LendingTenantLookup {
    /** The ISO 4217 code of [organisationId], or null when the tenant is unknown. */
    fun functionalCurrency(organisationId: UUID): String?

    /** The current business date of [organisationId], or null when it has none. */
    fun currentBusinessDate(organisationId: UUID): LocalDate?

    /**
     * The same date, holding it `FOR SHARE` until the caller's transaction ends, so a decision
     * taken on it cannot be passed by an advance. Requires a transaction; null when there is none.
     */
    fun lockCurrentBusinessDate(organisationId: UUID): LocalDate?

    /**
     * Whether [userId] has a membership of [organisationId], of any status. It holds that
     * membership until the caller's transaction ends, so that two people never link one login at
     * the same time. Requires a transaction.
     */
    fun lockStaffLogin(
        organisationId: UUID,
        userId: UUID,
    ): Boolean
}
