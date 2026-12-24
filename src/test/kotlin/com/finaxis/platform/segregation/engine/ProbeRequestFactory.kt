package com.finaxis.platform.segregation.engine

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.publishedPath
import com.finaxis.platform.segregation.OpenApiIndex
import com.finaxis.platform.segregation.OperationInfo
import com.finaxis.platform.segregation.PathKind
import com.finaxis.platform.segregation.QueryParameter
import com.finaxis.platform.segregation.ResourceKind
import com.finaxis.platform.segregation.RouteInfo
import com.finaxis.platform.segregation.SegregationRegistry
import com.finaxis.platform.segregation.SegregationTenant
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.web.util.UriUtils
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * Where one probe value goes in a request (decision M): a path variable, a uuid query parameter,
 * or the body placeholder at [placeholder] (its position among the template's `{{KIND}}`s).
 */
sealed interface Slot {
    /** The kind of the tenant resource the slot names. */
    val kind: ResourceKind

    /** A path variable [name] of the route. */
    data class Path(
        val name: String,
        override val kind: ResourceKind,
    ) : Slot

    /** A uuid query parameter [name]. */
    data class Query(
        val name: String,
        override val kind: ResourceKind,
    ) : Slot

    /** The body placeholder at position [placeholder] of its template. */
    data class Body(
        val placeholder: Int,
        override val kind: ResourceKind,
    ) : Slot
}

/** A route with its OpenAPI operation and the body sample the registry gives it (decision K). */
data class RouteShape(
    val route: RouteInfo,
    val operation: OperationInfo,
    val template: String?,
) {
    companion object {
        /** The shape of [route] as [index] publishes it, with its schema's body sample. */
        fun of(
            index: OpenApiIndex,
            route: RouteInfo,
        ): RouteShape {
            val operation = index.operation(route)
            val template = operation.bodySchema?.let { SegregationRegistry.BODY_SAMPLES[it] }
            return RouteShape(route, operation, template)
        }

        /**
         * Every shape of [route]: the schema's sample first, then the route's variants
         * ([SegregationRegistry.BODY_SAMPLE_VARIANTS]). A route with no variant has one shape.
         */
        fun allOf(
            index: OpenApiIndex,
            route: RouteInfo,
        ): List<RouteShape> {
            val primary = of(index, route)
            val variants =
                SegregationRegistry.BODY_SAMPLE_VARIANTS[route.key].orEmpty().map {
                    RouteShape(route, primary.operation, it)
                }
            return listOf(primary) + variants
        }
    }
}

/** One request the probes send: its method, its URI with the query string, and its body. */
data class ProbeCall(
    val method: HttpMethod,
    val uri: String,
    val body: String?,
    /** What [body] is sent as; JSON unless the route takes raw bytes. */
    val contentType: String = MediaType.APPLICATION_JSON_VALUE,
)

/**
 * Builds the probe requests of [ProbeEngine] (#514, decision M). Every identifier comes from the
 * owner's ids (the caller A, or B for a positive control) except the [Slot] overridden; the
 * `{{TODAY}}`, `{{TODAY_ISO}}` and `{{B_MARKER}}` placeholders resolve here.
 */
class ProbeRequestFactory(
    private val markerOfB: String,
    private val today: LocalDate,
) {
    /**
     * The request of [shape] with [owner]'s ids, except each slot in [overrides] takes its value.
     * A [lenient] call (a platform route, which refuses a tenant before it reads anything) takes a
     * fresh uuid for a variable the registry does not name, instead of failing.
     */
    fun call(
        shape: RouteShape,
        owner: SegregationTenant,
        overrides: Map<Slot, UUID>,
        lenient: Boolean = false,
        textOverrides: Map<String, String> = emptyMap(),
    ): ProbeCall = build(shape, owner, overrides, CallOptions(lenient, textOverrides, true, true))

    /**
     * The positive control's request of [shape] for [owner]: every required parameter as [call]
     * sends it, but no optional identifier filter. A filter set to one of the owner's resources
     * (an actor, a branch, an entity) matches no row of a list route that filters on it, so the
     * control of such a route would show nothing even for its own administrator. Its scope
     * parameters ([SegregationRegistry.CONTROL_SCOPE_PARAMETERS]) stay, to name the report's scope.
     */
    fun controlCall(
        shape: RouteShape,
        owner: SegregationTenant,
    ): ProbeCall = build(shape, owner, emptyMap(), CallOptions(false, emptyMap(), false, true))

    /**
     * The request of [shape] for [owner] with no optional identifier filter at all (#514 review
     * F8): [controlCall]'s request, which also drops the scope parameters when [keepScope] is
     * false. The scope parameters name a report's period; a report that cannot answer without one
     * refuses, and the caller resends with [keepScope] true.
     */
    fun unfilteredCall(
        shape: RouteShape,
        owner: SegregationTenant,
        keepScope: Boolean,
    ): ProbeCall = build(shape, owner, emptyMap(), CallOptions(false, emptyMap(), false, keepScope))

    private fun build(
        shape: RouteShape,
        owner: SegregationTenant,
        overrides: Map<Slot, UUID>,
        options: CallOptions,
    ): ProbeCall {
        val route = shape.route
        val path = pathValues(route, owner, overrides, options.lenient, options.textOverrides)
        val query = queryValues(route, shape.operation, owner, overrides, options)
        SegregationRegistry.RAW_BODIES[route.key]?.let {
            return ProbeCall(route.method, uriOf(route, path, query), it.body, it.contentType)
        }
        return ProbeCall(
            method = route.method,
            uri = uriOf(route, path, query),
            body =
                shape.template?.let {
                    withRowVersion(
                        fillBody(resolve(it), owner, overrides),
                        shape,
                        owner,
                    )
                },
        )
    }

    /**
     * The body with its `row_version` set to the owner's seeded version of the amended row
     * ([SegregationRegistry.ROW_VERSION_VALUES]), so the amend is not refused as stale first.
     */
    private fun withRowVersion(
        body: String,
        shape: RouteShape,
        owner: SegregationTenant,
    ): String {
        val key =
            shape.operation.bodySchema?.let { SegregationRegistry.ROW_VERSION_VALUES[it] }
                ?: return body
        val version = checkNotNull(owner.values[key]) { "${shape.route.key}: no $key" }
        val node = MAPPER.readTree(body) as ObjectNode
        node.put("row_version", version.toLong())
        return MAPPER.writeValueAsString(node)
    }

    /** The value of [slot] in [overrides], else [owner]'s id of its kind. */
    private fun valueOf(
        owner: SegregationTenant,
        slot: Slot,
        overrides: Map<Slot, UUID>,
    ): UUID = overrides[slot] ?: owner.id(slot.kind)

    /**
     * The path values of [route]. A [PathKind.NotAnId] variable takes its [textOverrides] entry,
     * else the owner's seeded value under its key; a variable with neither is a registry gap.
     */
    private fun pathValues(
        route: RouteInfo,
        owner: SegregationTenant,
        overrides: Map<Slot, UUID>,
        lenient: Boolean,
        textOverrides: Map<String, String>,
    ): Map<String, String> =
        route.pathVariables.associateWith { variable ->
            when (val kind = SegregationRegistry.pathKind(route, variable)) {
                is PathKind.Resource -> {
                    valueOf(owner, Slot.Path(variable, kind.kind), overrides).toString()
                }

                is PathKind.NotAnId -> {
                    textOverrides[variable]
                        ?: owner.values[kind.valueKey]
                        ?: run {
                            check(lenient) { "${route.key}: {$variable} has no seeded value" }
                            uuidV7().toString()
                        }
                }

                null -> {
                    check(lenient) { "${route.key}: {$variable} has no tenant id sample" }
                    uuidV7().toString()
                }
            }
        }

    private fun queryValues(
        route: RouteInfo,
        operation: OperationInfo,
        owner: SegregationTenant,
        overrides: Map<Slot, UUID>,
        options: CallOptions,
    ): Map<String, String> {
        val values = linkedMapOf<String, String>()
        for (parameter in operation.queryParameters) {
            if (droppedFromControl(parameter, options)) continue
            queryValue(route, parameter, owner, overrides, options)?.let {
                values[parameter.name] = it
            }
        }
        if (!options.optionalFilters) {
            SegregationRegistry.CONTROL_QUERIES[route.key].orEmpty().forEach { (name, sample) ->
                values[name] = resolve(ownerIds(sample, owner))
            }
        }
        return values
    }

    /** An optional identifier filter a positive control leaves out (see [controlCall]). */
    private fun droppedFromControl(
        parameter: QueryParameter,
        options: CallOptions,
    ): Boolean =
        !options.optionalFilters && parameter.uuid && !parameter.required &&
            (!options.keepScope || parameter.name !in SegregationRegistry.CONTROL_SCOPE_PARAMETERS)

    /** The value of one query parameter of [route], or null when it is not sent. */
    private fun queryValue(
        route: RouteInfo,
        parameter: QueryParameter,
        owner: SegregationTenant,
        overrides: Map<Slot, UUID>,
        options: CallOptions,
    ): String? {
        val kind = SegregationRegistry.queryParameterKind(route, parameter.name)
        return when {
            parameter.uuid && kind != null -> {
                valueOf(owner, Slot.Query(parameter.name, kind), overrides).toString()
            }

            parameter.uuid -> {
                check(options.lenient) { "${route.key}: query ${parameter.name} has no kind" }
                uuidV7().toString()
            }

            parameter.required -> {
                resolve(checkNotNull(SegregationRegistry.QUERY_SAMPLES[parameter.name]))
            }

            else -> {
                null
            }
        }
    }

    private fun uriOf(
        route: RouteInfo,
        path: Map<String, String>,
        query: Map<String, String>,
    ): String {
        val filled =
            path.entries.fold(publishedPath(route.pattern)) { uri, (name, value) ->
                uri.replace("{$name}", value)
            }
        if (query.isEmpty()) return filled
        val string =
            query.entries.joinToString("&") { (name, value) ->
                "$name=${UriUtils.encodeQueryParam(value, StandardCharsets.UTF_8)}"
            }
        return "$filled?$string"
    }

    /** Replaces each quoted `"{{KIND}}"` in [template], in order, with the slot's uuid. */
    private fun fillBody(
        template: String,
        owner: SegregationTenant,
        overrides: Map<Slot, UUID>,
    ): String {
        var placeholder = 0
        return BODY_PLACEHOLDER.replace(template) { match ->
            val kind = ResourceKind.valueOf(match.groupValues[1])
            val value = valueOf(owner, Slot.Body(placeholder, kind), overrides)
            placeholder++
            "\"$value\""
        }
    }

    /** [sample] with each `{{OWNER_ID:KIND}}` replaced by the owner's own id of that kind. */
    private fun ownerIds(
        sample: String,
        owner: SegregationTenant,
    ): String =
        OWNER_ID.replace(sample) { owner.id(ResourceKind.valueOf(it.groupValues[1])).toString() }

    /** Resolves the date and marker placeholders of a query sample. */
    private fun resolve(sample: String): String =
        sample
            .replace("{{TODAY}}", today.format(DMY))
            .replace("{{TODAY_ISO}}", today.toString())
            .replace("{{TODAY_INSTANT}}", today.atStartOfDay(BUSINESS_ZONE).toInstant().toString())
            .replace("{{B_MARKER}}", markerOfB)

    /** The placeholders of a body template, and the kinds of the slots they stand for. */
    companion object {
        private val DMY = DateTimeFormatter.ofPattern("dd-MM-yyyy")
        private val OWNER_ID = Regex("\\{\\{OWNER_ID:([A-Z_]+)}}")

        /** The zone the tenants' business dates are read in (Africa/Nairobi, the seeded market). */
        private val BUSINESS_ZONE: ZoneId = ZoneId.of("Africa/Nairobi")
        private val BODY_PLACEHOLDER = Regex("\"\\{\\{([A-Z_]+)}}\"")
        private val MAPPER: JsonMapper = ApiJsonCodec().mapper

        /** The date and marker placeholders [resolve] fills before a body's kinds are read. */
        private val RESOLVED_PLACEHOLDERS =
            setOf("TODAY", "TODAY_ISO", "TODAY_INSTANT", "B_MARKER")

        /**
         * The kinds of the body placeholders of [template], in order (decision M). A date or
         * marker placeholder is not a kind: it is resolved before the body is filled (#519).
         */
        fun placeholdersOf(template: String): List<ResourceKind> =
            BODY_PLACEHOLDER
                .findAll(template)
                .map { it.groupValues[1] }
                .filterNot { it in RESOLVED_PLACEHOLDERS }
                .map { ResourceKind.valueOf(it) }
                .toList()
    }
}

/**
 * How a request is built beyond the owner's ids: [lenient] takes a fresh uuid for an unnamed
 * variable, [textOverrides] replaces a text variable, and [optionalFilters] keeps the optional
 * identifier filters (false for a positive control, see [ProbeRequestFactory.controlCall]).
 * [keepScope] keeps the scope parameters when the filters are dropped.
 */
private data class CallOptions(
    val lenient: Boolean,
    val textOverrides: Map<String, String>,
    val optionalFilters: Boolean,
    val keepScope: Boolean,
)
