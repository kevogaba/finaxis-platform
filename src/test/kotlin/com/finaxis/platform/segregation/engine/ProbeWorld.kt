package com.finaxis.platform.segregation.engine

import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.segregation.SegregationTenant
import com.finaxis.platform.segregation.SegregationTenants
import com.finaxis.platform.segregation.businessDate

/**
 * What the probes act with (#514, decision L): tenant A, the caller, tenant B, the target, their
 * tokens and the request factory. [foreign] is the set of lower-cased strings no response A
 * receives may contain (oracle 2). It is read again by [refresh] before each route's probes and
 * before B's positive control (review item 9): B's own rows change during the run (the audit
 * export records one), so a set taken once would not name them.
 */
class ProbeWorld(
    tenants: SegregationTenants,
    adminCodes: Set<String>,
    private val foreignOf: () -> Set<String>,
) {
    /** The caller's tenant. */
    val a: SegregationTenant = tenants.a

    /** The target tenant. */
    val b: SegregationTenant = tenants.b

    /** A's administrator, holding [adminCodes]. */
    val tokenA: AppPrincipalAuthenticationToken = tenants.tokenOf(a, adminCodes)

    /** B's administrator, holding [adminCodes], for the positive controls. */
    val tokenB: AppPrincipalAuthenticationToken = tenants.tokenOf(b, adminCodes)

    /**
     * Builds the requests of the probes, with B's marker for `{{B_MARKER}}` and A's business date
     * for `{{TODAY}}`, read from the seeded data (Part 0 item 6), never from the JVM clock.
     */
    val factory: ProbeRequestFactory = ProbeRequestFactory(b.marker, a.businessDate())

    /** The lower-cased strings no response A receives may contain (decision L, oracle 2). */
    var foreign: Set<String> = emptySet()
        private set

    init {
        refresh()
    }

    /** Reads B's identifiers and text again into [foreign]. */
    fun refresh() {
        foreign = foreignOf().map { it.lowercase() }.toSet()
    }
}
