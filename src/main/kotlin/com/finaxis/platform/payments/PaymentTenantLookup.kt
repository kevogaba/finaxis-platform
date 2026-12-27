package com.finaxis.platform.payments

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What a society and one of its branches are called, as a receipt slip prints them. */
data class PaymentPlaceNames(
    val organisation: String,
    val branch: String,
)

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

    /**
     * The current business date, null unless the day is `OPEN`. Its row is held `FOR SHARE` until
     * the caller's transaction ends, so that a close waits for it. Requires a transaction.
     */
    fun lockOpenBusinessDate(organisationId: UUID): LocalDate?

    /** What the society and its branch [branchId] are called, null when there is no such branch. */
    fun placeNames(
        organisationId: UUID,
        branchId: UUID,
    ): PaymentPlaceNames?

    /** The current business date whatever its state, or null when the tenant has none. */
    fun currentBusinessDate(organisationId: UUID): LocalDate?

    /** The account mapping set of the tenant's tills and holdings (ADR 0067 M2), if stated. */
    fun paymentsMappingSetId(organisationId: UUID): UUID?

    /** The notes and coins the tenant counts, highest first; empty when it states none. */
    fun cashDenominations(organisationId: UUID): List<BigDecimal>
}
