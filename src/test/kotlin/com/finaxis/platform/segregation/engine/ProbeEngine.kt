package com.finaxis.platform.segregation.engine

import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.segregation.OpenApiIndex
import com.finaxis.platform.segregation.RouteInfo
import com.finaxis.platform.segregation.RouteScope
import com.finaxis.platform.segregation.SegregationRegistry
import com.finaxis.platform.segregation.SegregationTenant
import com.finaxis.platform.segregation.SegregationTenants
import org.springframework.test.web.servlet.MockMvc

/**
 * The tenant-segregation engine (#514, decisions L, M and P): tries every route in [run] as tenant
 * A with tenant B's identifiers and reports what the five oracles found.
 *
 * Tenant routes get the differential, foreign-data, positive-control and table-digest oracles; a
 * platform route gets oracle 5. The digest of B's rows is taken before each route, again after
 * A's probes (any change is attributed to the route), and again after B's own positive control,
 * which becomes the next route's baseline. So B's own GET may write its own rows (the audit export
 * records one) without that write being attributed to A's probes, and no table is exempt.
 *
 * The foreign-data strings are B's ids and guids in every digested table, B's marker and the text
 * that carries it, and B's organisation code ([tenantCodes]). [adminCodes] are the permission codes
 * each administrator holds.
 *
 * Known limits: a route whose probe pair answers the same `404`, `409` or `422` for both ids has no
 * differential baseline of its own (decision L), so only the foreign-data and digest oracles judge
 * it. A value-only path variable (decision M) has no unknown-id baseline either.
 */
class ProbeEngine(
    mockMvc: MockMvc,
    index: OpenApiIndex,
    tenants: SegregationTenants,
    tenantCodes: Set<String>,
    adminCodes: Set<String>,
    private val digest: TenantDataDigest,
) {
    private val b: SegregationTenant = tenants.b
    private val world =
        ProbeWorld(tenants, adminCodes) {
            digest.identifiersOf(b.organisationId) + b.foreignText() + tenantCodes
        }
    private val sender = ProbeSender(mockMvc, ApiJsonCodec().mapper)
    private val tenantProbe = TenantRouteProbe(index, sender, world)
    private val platformProbe = PlatformRouteProbe(index, sender, world)

    /** Probes [routes] in key order, digests B around each route, and returns every finding. */
    fun run(routes: List<RouteInfo>): SegregationRun {
        val initial = digest.take(b.organisationId, EXEMPT)
        var baseline = initial
        val moved = linkedSetOf<String>()
        val probed =
            routes.sortedBy { it.key }.map { route ->
                val attributed = mutableListOf<Finding>()
                world.refresh()
                val result =
                    probeRoute(route) {
                        val after = digest.take(b.organisationId, EXEMPT)
                        val changed = changedTables(baseline, after)
                        moved += changed
                        attributed +=
                            changed.map {
                                Finding(
                                    FindingType.TENANT_DATA_CHANGED,
                                    route.key,
                                    null,
                                    FindingDetail.table(it),
                                )
                            }
                    }
                // B's own positive control may write B's rows; they are the next baseline.
                baseline = digest.take(b.organisationId, EXEMPT)
                result.copy(
                    findings = result.findings + attributed + notExercisedFindings(route, result),
                )
            }
        return SegregationRun(
            routes = probed.map { it.result },
            findings = probed.flatMap { it.findings },
            tables = tableResults(baseline, moved),
        )
    }

    /** Probes [route] with its scope's probes; [afterTenantA] runs before B's positive control. */
    private fun probeRoute(
        route: RouteInfo,
        afterTenantA: () -> Unit,
    ): Probed =
        when (route.scope) {
            RouteScope.TENANT -> {
                tenantProbe.probe(route, afterTenantA)
            }

            RouteScope.PLATFORM -> {
                // A platform route has no positive control, so its digest is taken after the probe.
                platformProbe.probe(route).also { afterTenantA() }
            }

            RouteScope.AUTH, RouteScope.INFRASTRUCTURE -> {
                error("${route.key}: the engine probes tenant and platform routes only")
            }
        }

    /**
     * The registry's rule (decision L): a route whose probe pair is not exercised must be listed in
     * `NOT_EXERCISED`, and a listed route whose probes are all exercised is stale.
     */
    private fun notExercisedFindings(
        route: RouteInfo,
        probed: Probed,
    ): List<Finding> =
        NotExercisedRule.findings(
            route.key,
            route.key in SegregationRegistry.NOT_EXERCISED,
            probed.result.probes,
        )

    private fun changedTables(
        before: Map<String, Pair<Long, String>>,
        after: Map<String, Pair<Long, String>>,
    ): List<String> = (before.keys + after.keys).filter { before[it] != after[it] }.sorted()

    /**
     * The table results of the run: B's row count from the final [baseline], and `unchanged` when
     * no probe of A moved the table. (B's own positive controls are not probes of A; their writes
     * are not counted against it.)
     */
    private fun tableResults(
        baseline: Map<String, Pair<Long, String>>,
        moved: Set<String>,
    ): List<TableDigestResult> =
        baseline
            .map { (table, value) ->
                TableDigestResult(
                    table = table,
                    rowsOfB = value.first,
                    unchanged = table !in moved,
                )
            }.sortedBy { it.table }

    private companion object {
        val EXEMPT: Set<String> = SegregationRegistry.DIGEST_EXEMPT_TABLES.keys
    }
}

/**
 * The not-exercised rule of decision L as a pure function (review item 3): a route with a probe
 * pair that is not exercised must be listed in `NOT_EXERCISED`, and a listed route whose probes are
 * all exercised is stale.
 */
internal object NotExercisedRule {
    /** The findings of [routeKey], listed or not, over its [probes]. */
    fun findings(
        routeKey: String,
        listed: Boolean,
        probes: List<ProbeResult>,
    ): List<Finding> {
        val unexercised = probes.any { it.outcome == ProbeOutcome.NOT_EXERCISED }
        return when {
            unexercised && !listed -> {
                listOf(Finding(FindingType.NOT_EXERCISED_UNLISTED, routeKey, null, NOT_LISTED))
            }

            listed && probes.isNotEmpty() && !unexercised -> {
                listOf(Finding(FindingType.NOT_EXERCISED_STALE, routeKey, null, NOW_EXERCISED))
            }

            else -> {
                emptyList()
            }
        }
    }

    private const val NOT_LISTED =
        "a probe pair is not exercised and the route is not in NOT_EXERCISED"
    private const val NOW_EXERCISED =
        "the route is listed in NOT_EXERCISED but its probes are exercised"
}
