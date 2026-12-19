package com.finaxis.platform.regulatory.application.bindings

import java.time.LocalDate
import java.util.UUID

/** The markets this deployment serves (ADR 0060 D8), read from `finaxis.deployment.markets`. */
fun interface DeploymentMarkets {
    /** Whether [marketCode] is one of `finaxis.deployment.markets`. */
    fun serves(marketCode: String): Boolean
}

/**
 * What the binding rules read about a tenant. [status] stays a `String`: the organisation
 * lifecycle's enum is lifecycle's, and regulatory does not depend on lifecycle.
 */
data class BindingTenant(
    val organisationId: UUID,
    val countryCode: String,
    val status: String,
)

/** The tenant reads of the binding rules, from `organisation` and `business_date` (#512). */
interface BindingTenantFacts {
    /**
     * The organisation row locked `FOR SHARE`, or null when it does not exist. Needs a
     * transaction.
     */
    fun lockShared(organisationId: UUID): BindingTenant?

    /**
     * The organisation row, read without a lock, or null when it does not exist. A read-only
     * transaction may call it: `FOR SHARE` is refused there, so the tenant detail uses this.
     */
    fun find(organisationId: UUID): BindingTenant?

    /**
     * The tenant's current business date locked `FOR SHARE`, or null when it has none. Needs a
     * transaction.
     */
    fun lockBusinessDate(organisationId: UUID): LocalDate?
}
