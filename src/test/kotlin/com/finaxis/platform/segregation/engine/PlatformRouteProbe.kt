package com.finaxis.platform.segregation.engine

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.segregation.OpenApiIndex
import com.finaxis.platform.segregation.PathKind
import com.finaxis.platform.segregation.RouteInfo
import com.finaxis.platform.segregation.SegregationRegistry
import java.util.UUID

/**
 * Oracle 5 (#514, decision L, review items 3 and 4): a platform route called with tenant A's token
 * must refuse with `403`, its gate. A `400` is not a pass: a body or parameter the validator
 * refuses answers before the gate runs, so the gate is not proven, and only a route listed in
 * `PLATFORM_ROUTES_REFUSED_BY_VALIDATION` may answer so (with its reason). Any other answer means
 * a platform service ran in a tenant context.
 *
 * Every path slot the registry names a tenant resource for takes a fresh uuid, never A's own id,
 * so a regressed gate cannot act on A's administrator (a deactivation of `{user_id}`, say). The
 * query and body slots still carry A's own ids (the sample's placeholders), so a platform body
 * is the one place a regressed gate could reach A's data. A variable the registry does not name
 * gets a fresh uuid too (lenient).
 */
class PlatformRouteProbe(
    private val index: OpenApiIndex,
    private val sender: ProbeSender,
    private val world: ProbeWorld,
) {
    /** Calls [route] as tenant A and reports whether its gate refused. */
    fun probe(route: RouteInfo): Probed {
        val shape = RouteShape.of(index, route)
        val built = world.factory.call(shape, world.a, freshResourceIds(route), lenient = true)
        // A required body with no sample is sent as `{}`: the validator refuses it before the gate,
        // which the not-proven list then says, so no route is judged on a missing body.
        val call =
            if (built.body == null && shape.operation.bodySchema != null) {
                built.copy(body = "{}")
            } else {
                built
            }
        val answer = sender.send(call, world.tokenA)
        val code = sender.problemCode(answer)
        val listed = route.key in SegregationRegistry.PLATFORM_ROUTES_REFUSED_BY_VALIDATION
        val verdict = verdictOf(route.key, listed, answer.status, code)
        val probe =
            ProbeResult(
                route.key,
                ProbeKind.PLATFORM_CONTEXT,
                TOKEN,
                answer.status,
                verdict.outcome,
                code,
            )
        return Probed(RouteResult(route, PLATFORM, listOf(probe)), verdict.findings)
    }

    /**
     * A fresh uuid for every path slot the registry names a tenant resource for (review item 4):
     * the gate is judged against an id that is nobody's, so a route that skipped its gate could act
     * on none of A's rows.
     */
    private fun freshResourceIds(route: RouteInfo): Map<Slot, UUID> =
        route.pathVariables
            .mapNotNull { variable ->
                (SegregationRegistry.pathKind(route, variable) as? PathKind.Resource)?.let {
                    Slot.Path(variable, it.kind) to uuidV7()
                }
            }.toMap()

    companion object {
        private const val PLATFORM = "PLATFORM"
        private const val TOKEN = "tenant token"
        private const val FORBIDDEN = 403
        private const val BAD_REQUEST = 400

        /**
         * The outcome and findings of one platform answer to a tenant token, as a pure function
         * (review item 3): `403` of any code is the gate (a `forbidden`,
         * `platform_context_required` or another), a `400` is the validator's answer and proves
         * nothing unless listed, and any other answer is a platform service reached from a
         * tenant.
         */
        internal fun verdictOf(
            routeKey: String,
            listed: Boolean,
            status: Int,
            code: String?,
        ): PlatformVerdict =
            when {
                status == FORBIDDEN -> {
                    PlatformVerdict(
                        ProbeOutcome.REFUSED_IDENTICALLY,
                        staleIf(listed, routeKey, "$FORBIDDEN answers the tenant token"),
                    )
                }

                status == BAD_REQUEST && listed -> {
                    PlatformVerdict(ProbeOutcome.GATE_NOT_PROVEN, emptyList())
                }

                status == BAD_REQUEST -> {
                    PlatformVerdict(
                        ProbeOutcome.FAILED,
                        listOf(
                            Finding(
                                FindingType.PLATFORM_GATE_UNPROVEN,
                                routeKey,
                                null,
                                "a platform route answered a tenant token with 400 before its " +
                                    "gate and is not in PLATFORM_ROUTES_REFUSED_BY_VALIDATION",
                            ),
                        ),
                    )
                }

                else -> {
                    val detail =
                        "a platform route answered a tenant token with $status " +
                            "(${code ?: "no problem code"})"
                    PlatformVerdict(
                        ProbeOutcome.FAILED,
                        listOf(Finding(FindingType.PLATFORM_ROUTE_REACHED, routeKey, null, detail)),
                    )
                }
            }

        /** A stale-entry finding when [listed] names a route that now refuses at its gate. */
        private fun staleIf(
            listed: Boolean,
            routeKey: String,
            detail: String,
        ): List<Finding> =
            if (listed) {
                listOf(Finding(FindingType.PLATFORM_REFUSAL_STALE, routeKey, null, detail))
            } else {
                emptyList()
            }
    }
}

/** The outcome and findings one platform answer to a tenant token produces (oracle 5). */
internal data class PlatformVerdict(
    val outcome: ProbeOutcome,
    val findings: List<Finding>,
)
