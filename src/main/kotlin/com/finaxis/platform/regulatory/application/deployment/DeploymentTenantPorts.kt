package com.finaxis.platform.regulatory.application.deployment

import java.util.UUID

/** Tenants of one country in one status that the market check found (#514). */
data class TenantGroup(
    val countryCode: String,
    val status: String,
    val count: Long,
)

/**
 * Read-only queries of the deployment start-up checks (#514, ADR 0060 D8, Q13). Every query
 * excludes the `PLATFORM` organisation, and none reads tenant text (names, codes, emails).
 */
interface DeploymentTenantStore {
    /** Tenants whose `country_code` is not in [markets], counted by country and status. */
    fun countOutside(markets: Set<String>): List<TenantGroup>

    /** Up to [limit] ids, ascending, of tenants outside [markets] in one of [statuses]. */
    fun sampleOutside(
        markets: Set<String>,
        statuses: Set<String>,
        limit: Int,
    ): List<UUID>

    /** How many tenants in [statuses] have no binding in force on their business date. */
    fun countUnbound(statuses: Set<String>): Long

    /** Up to [limit] ids, ascending, of those tenants. */
    fun sampleUnbound(
        statuses: Set<String>,
        limit: Int,
    ): List<UUID>
}

/** What the market check found: groups that refuse, groups that only warn, and sample ids. */
data class MarketFindings(
    val refused: List<TenantGroup>,
    val refusedSample: List<UUID>,
    val warned: List<TenantGroup>,
    val warnedSample: List<UUID>,
)

/** What the binding check found: how many tenants are unbound, and the first few ids. */
data class BindingFindings(
    val unbound: Long,
    val sample: List<UUID>,
)
