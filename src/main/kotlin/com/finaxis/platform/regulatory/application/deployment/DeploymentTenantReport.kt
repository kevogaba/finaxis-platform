package com.finaxis.platform.regulatory.application.deployment

import com.finaxis.platform.regulatory.config.DeploymentMarketsProperties
import org.springframework.stereotype.Service
import java.util.UUID

/**
 * Computes the findings of the two deployment start-up checks (#514, ADR 0060 D8, Q13) from the
 * read-only [DeploymentTenantStore] and the configured `finaxis.deployment.markets`. It decides
 * nothing about modes or refusals; `DeploymentTenantStartupCheck` does.
 *
 * A tenant in a live status (see [LIVE_STATUSES]) outside the markets is `refused`; one in any
 * other status is `warned` (a draft cannot go live outside the markets, and a terminated tenant is
 * never served). A tenant in [BOUND_STATUSES] with no binding in force is unbound.
 */
@Service
class DeploymentTenantReport(
    private val store: DeploymentTenantStore,
    private val properties: DeploymentMarketsProperties,
) {
    /** The market findings, split by whether the status is live. */
    fun markets(): MarketFindings {
        val markets = properties.markets.toSet()
        val groups = store.countOutside(markets)
        val (refused, warned) = groups.partition { it.status in LIVE_STATUSES }
        return MarketFindings(
            refused = refused,
            refusedSample = sampleIfAny(refused, markets),
            warned = warned,
            warnedSample = sampleIfAny(warned, markets),
        )
    }

    /** The binding findings for tenants in [BOUND_STATUSES]. */
    fun bindings(): BindingFindings =
        BindingFindings(
            unbound = store.countUnbound(BOUND_STATUSES),
            sample = store.sampleUnbound(BOUND_STATUSES, SAMPLE_SIZE),
        )

    /**
     * Ids of the tenants outside [markets] in exactly the statuses [groups] counted, asked only
     * when [groups] found any. Taking the statuses from the groups keeps a sample and its count
     * from drifting apart.
     */
    private fun sampleIfAny(
        groups: List<TenantGroup>,
        markets: Set<String>,
    ): List<UUID> {
        if (groups.isEmpty()) return emptyList()
        val statuses = groups.map { it.status }.toSet()
        return store.sampleOutside(markets, statuses, SAMPLE_SIZE)
    }

    /** Constants of the report. */
    companion object {
        /** Statuses whose tenant is live: served, or about to be. Outside the markets, refused. */
        val LIVE_STATUSES: Set<String> =
            setOf("PROVISIONING", "ACTIVE", "SUSPENDED", "DEPROVISIONING")

        /** Statuses an operator binds by hand; the binding check looks only at these. */
        val BOUND_STATUSES: Set<String> = setOf("ACTIVE", "SUSPENDED")

        /** How many ids each finding names. */
        const val SAMPLE_SIZE: Int = 10
    }
}
