package com.finaxis.platform.segregation

import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.scanRestControllers
import com.finaxis.platform.segregation.engine.ProbeRequestFactory
import com.finaxis.platform.segregation.engine.RouteShape
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.http.HttpMethod
import org.springframework.test.web.servlet.MockMvc
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping
import tools.jackson.databind.JsonNode

/**
 * The route inventory is complete and the registries describe it (decision K): every production
 * controller contributes a route, every route has the identifiers and samples the probes need, and
 * no registry entry is stale. A failure names the route and the registry map to edit.
 */
@SegregationTest
class RouteInventoryRuleTests(
    private val mockMvc: MockMvc,
    private val apiJsonCodec: ApiJsonCodec,
    @Qualifier("requestMappingHandlerMapping")
    private val handlerMapping: RequestMappingHandlerMapping,
) {
    private val routes: List<RouteInfo> by lazy {
        SegregationRouteInventory.collect(handlerMapping, SegregationRouteInventory.production)
    }

    private val tenantRoutes: List<RouteInfo> by lazy {
        routes.filter { it.scope == RouteScope.TENANT }
    }

    private val index: OpenApiIndex by lazy { OpenApiIndex.load(mockMvc, apiJsonCodec) }

    /** Tenant and platform routes with their OpenAPI operation (the probed ones, decision K). */
    private val documentedRoutes: List<Pair<RouteInfo, OperationInfo>> by lazy {
        routes
            .filter { it.scope == RouteScope.TENANT || it.scope == RouteScope.PLATFORM }
            .mapNotNull { route -> index.operationOrNull(route)?.let { route to it } }
    }

    private companion object {
        val PLACEHOLDER = Regex("""\{\{[A-Z_]+\}\}""")
    }

    /** Tenant routes with their OpenAPI operation; a route the document lacks is not here. */
    private val documentedTenantRoutes: List<Pair<RouteInfo, OperationInfo>> by lazy {
        tenantRoutes.mapNotNull { route -> index.operationOrNull(route)?.let { route to it } }
    }

    @Test
    fun `every production controller contributes a route`() {
        val controllers = routes.map { it.controller }.toSet()
        val missing = scanRestControllers().map { it.name }.filter { it !in controllers }

        assertThat(missing)
            .describedAs("production controllers with no route in the inventory")
            .isEmpty()
    }

    @Test
    fun `every route outside the API is a known infrastructure route`() {
        val found = routes.filter { it.scope == RouteScope.INFRASTRUCTURE }.map { it.key }.toSet()

        assertSameKeys(found, SegregationRegistry.INFRASTRUCTURE_ROUTES, "INFRASTRUCTURE_ROUTES")
    }

    @Test
    fun `the auth routes are the hand-probed set`() {
        val found = routes.filter { it.scope == RouteScope.AUTH }.map { it.key }.toSet()

        assertSameKeys(found, SegregationRegistry.AUTH_ROUTES, "AUTH_ROUTES")
    }

    @Test
    fun `every tenant path variable has a kind`() {
        val missing =
            tenantRoutes.flatMap { route ->
                route.pathVariables
                    .filter { SegregationRegistry.pathKind(route, it) == null }
                    .map { variable ->
                        val keys = SegregationRegistry.pathLookupKeys(route, variable)
                        "${route.key} -> ${keys.joinToString(" or ")}"
                    }
            }

        assertThat(missing)
            .describedAs(
                "tenant path variables with no key in SegregationRegistry.PATH_VARIABLE_KINDS",
            ).isEmpty()
    }

    @Test
    fun `every uuid query parameter of a tenant route has a kind`() {
        val missing =
            documentedTenantRoutes.flatMap { (route, operation) ->
                operation.queryParameters
                    .filter { it.uuid }
                    .filter { SegregationRegistry.queryParameterKind(route, it.name) == null }
                    .map { "${route.key} -> query ${it.name}" }
            }

        assertThat(missing)
            .describedAs(
                "uuid query parameters with no key in SegregationRegistry.QUERY_PARAMETER_KINDS " +
                    "(or QUERY_PARAMETER_KIND_OVERRIDES for that route)",
            ).isEmpty()
    }

    @Test
    fun `every required non-uuid query parameter of a tenant route has a sample`() {
        val missing =
            documentedTenantRoutes.flatMap { (route, operation) ->
                operation.queryParameters
                    .filter {
                        it.required && !it.uuid && it.name !in SegregationRegistry.QUERY_SAMPLES
                    }.map { "${route.key} -> query ${it.name}" }
            }

        assertThat(missing)
            .describedAs(
                "required query parameters with no key in SegregationRegistry.QUERY_SAMPLES",
            ).isEmpty()
    }

    @Test
    fun `a structured query parameter of a tenant route is on the explicit allow-list`() {
        val unlisted =
            documentedTenantRoutes.flatMap { (route, operation) ->
                val allowed = SegregationRegistry.STRUCTURED_QUERY_PARAMETERS
                operation.queryParameters
                    .filter { it.structured }
                    .filter { it.name !in allowed }
                    .map { "${route.key} -> query ${it.name}" }
            }

        assertThat(unlisted)
            .describedAs(
                "array or object query parameters, not in " +
                    "SegregationRegistry.STRUCTURED_QUERY_PARAMETERS (list them with a reason, " +
                    "or make them scalar)",
            ).isEmpty()
    }

    @Test
    fun `every probed mutation with a body has a body sample`() {
        val missing =
            documentedRoutes
                .filter { (route, operation) ->
                    route.method != HttpMethod.GET && operation.bodySchema != null &&
                        (
                            route.bodyCarriedRead ||
                                route.scope == RouteScope.PLATFORM ||
                                hasResourcePathVariable(route) ||
                                operation.bodyUuidPaths.isNotEmpty()
                        )
                }.mapNotNull { (route, operation) ->
                    val schema = checkNotNull(operation.bodySchema)
                    if (schema in SegregationRegistry.BODY_SAMPLES) {
                        null
                    } else {
                        "${route.key} -> body $schema"
                    }
                }

        assertThat(missing)
            .describedAs("probed mutations with no entry in SegregationRegistry.BODY_SAMPLES")
            .isEmpty()
    }

    /**
     * Every uuid field of a request body is sampled as a placeholder (review item 1): each field
     * the schema publishes holds `{{KIND}}` in at least one of its samples, so a probe reaches it.
     * A field left out on purpose is listed in `BODY_UUID_PATHS_NOT_PROBED` with its reason.
     */
    @Test
    fun `every uuid field of a sampled body is a placeholder, and every one is sampled`() {
        val problems =
            documentedRoutes.mapNotNull { it.second.bodySchema }.toSet().flatMap { schema ->
                val samples = samplesOf(schema).map { apiJsonCodec.mapper.readTree(it) }
                uuidPathsOf(schema).flatMap { path ->
                    val values = samples.flatMap { valuesAt(it, path) }
                    val notProbed =
                        "$schema|$path" in SegregationRegistry.BODY_UUID_PATHS_NOT_PROBED
                    when {
                        values.isEmpty() && notProbed -> {
                            emptyList()
                        }

                        values.isEmpty() -> {
                            listOf("$schema: $path is not sampled")
                        }

                        else -> {
                            values
                                .filterNot { PLACEHOLDER.matches(it.asString()) }
                                .map { "$schema: $path is not a placeholder" }
                        }
                    }
                }
            }

        assertThat(problems)
            .describedAs("uuid fields of body samples that are not sampled as placeholders")
            .isEmpty()
    }

    @Test
    fun `every body sample is used by a route`() {
        val used = documentedRoutes.mapNotNull { it.second.bodySchema }.toSet()
        val stale = SegregationRegistry.BODY_SAMPLES.keys - used

        assertThat(stale)
            .describedAs("BODY_SAMPLES entries no route uses (remove them)")
            .isEmpty()
    }

    @Test
    fun `every uuid field left out of the samples on purpose is a uuid field and is not sampled`() {
        val stale =
            SegregationRegistry.BODY_UUID_PATHS_NOT_PROBED.keys.filter { key ->
                val schema = key.substringBefore('|')
                val path = key.substringAfter('|')
                val isUuid = path in uuidPathsOf(schema)
                val sampled =
                    samplesOf(
                        schema,
                    ).any { valuesAt(apiJsonCodec.mapper.readTree(it), path).isNotEmpty() }
                !isUuid || sampled
            }

        assertThat(stale)
            .describedAs(
                "BODY_UUID_PATHS_NOT_PROBED entries sampled or not a uuid field (remove them)",
            ).isEmpty()
    }

    @Test
    fun `every body sample variant belongs to a route with a body`() {
        val bodied =
            documentedRoutes.filter { it.second.bodySchema != null }.map { it.first.key }.toSet()
        val stale = SegregationRegistry.BODY_SAMPLE_VARIANTS.keys - bodied

        assertThat(stale)
            .describedAs("BODY_SAMPLE_VARIANTS entries that name no route with a body")
            .isEmpty()
    }

    @Test
    fun `the platform refusal and must-show registries name routes of their scope`() {
        val platform = routes.filter { it.scope == RouteScope.PLATFORM }.map { it.key }.toSet()
        val listed = SegregationRegistry.PLATFORM_ROUTES_REFUSED_BY_VALIDATION.keys - platform
        val mustShow =
            SegregationRegistry.MUST_SHOW_TENANT_DATA.keys - tenantRoutes.map { it.key }.toSet()

        assertThat(listed)
            .describedAs("PLATFORM_ROUTES_REFUSED_BY_VALIDATION entries naming no platform route")
            .isEmpty()
        assertThat(mustShow)
            .describedAs("MUST_SHOW_TENANT_DATA entries naming no tenant route")
            .isEmpty()
    }

    /** The samples of [schema]: its schema sample and each variant of a route that takes it. */
    private fun samplesOf(schema: String): List<String> =
        listOfNotNull(SegregationRegistry.BODY_SAMPLES[schema]) +
            documentedRoutes
                .filter { (_, operation) -> operation.bodySchema == schema }
                .flatMap { (route, _) ->
                    SegregationRegistry.BODY_SAMPLE_VARIANTS[route.key].orEmpty()
                }

    /** The uuid field paths of the request body [schema], over every route that takes it. */
    private fun uuidPathsOf(schema: String): Set<String> =
        documentedRoutes
            .filter { (_, operation) -> operation.bodySchema == schema }
            .flatMap { (_, operation) -> operation.bodyUuidPaths }
            .toSet()

    private fun hasResourcePathVariable(route: RouteInfo): Boolean =
        route.pathVariables.any { SegregationRegistry.pathKind(route, it) is PathKind.Resource }

    /** The JSON nodes at [path] (dotted names, `[]` for each array element). */
    private fun valuesAt(
        root: JsonNode,
        path: String,
    ): List<JsonNode> =
        path
            .split('.')
            .fold(listOf(root)) { nodes, segment ->
                val name = segment.removeSuffix("[]")
                nodes.flatMap { node ->
                    val field = node.path(name)
                    if (segment.endsWith("[]")) field.toList() else listOf(field)
                }
            }.filterNot { it.isMissingNode }

    @Test
    fun `every tenant route has an OpenAPI operation`() {
        val undocumented = tenantRoutes.filter { index.operationOrNull(it) == null }.map { it.key }

        assertThat(undocumented)
            .describedAs("tenant routes absent from /v3/api-docs")
            .isEmpty()
    }

    @Test
    fun `every path-variable and query-parameter entry is used`() {
        val usedPathKeys =
            routes
                .filter { it.scope == RouteScope.TENANT || it.scope == RouteScope.PLATFORM }
                .flatMap { route ->
                    route.pathVariables.mapNotNull { variable ->
                        SegregationRegistry.resolvedPathKey(route, variable)
                    }
                }.toSet()
        val uuidParameters =
            documentedTenantRoutes.flatMap { (route, operation) ->
                operation.queryParameters.filter { it.uuid }.map { route to it.name }
            }
        val usedUuidQueries = uuidParameters.map { it.second }.toSet()
        val candidateOverrideKeys =
            uuidParameters.map { (route, name) -> SegregationRegistry.overrideKey(route, name) }
        val usedSampleQueries =
            documentedTenantRoutes
                .flatMap { (_, operation) ->
                    operation.queryParameters.filter { it.required && !it.uuid }
                }.map { it.name }
                .toSet()
        val usedStructuredQueries =
            documentedTenantRoutes
                .flatMap { (_, operation) -> operation.queryParameters.filter { it.structured } }
                .map { it.name }
                .toSet()

        val stale =
            listOf(
                staleEntries(
                    "PATH_VARIABLE_KINDS",
                    SegregationRegistry.PATH_VARIABLE_KINDS.keys,
                    usedPathKeys,
                ),
                staleEntries(
                    "QUERY_PARAMETER_KINDS",
                    SegregationRegistry.QUERY_PARAMETER_KINDS.keys,
                    usedUuidQueries,
                ),
                staleEntries(
                    "QUERY_PARAMETER_KIND_OVERRIDES",
                    SegregationRegistry.QUERY_PARAMETER_KIND_OVERRIDES.keys,
                    candidateOverrideKeys.toSet(),
                ),
                staleEntries(
                    "QUERY_SAMPLES",
                    SegregationRegistry.QUERY_SAMPLES.keys,
                    usedSampleQueries,
                ),
                staleEntries(
                    "STRUCTURED_QUERY_PARAMETERS",
                    SegregationRegistry.STRUCTURED_QUERY_PARAMETERS.keys,
                    usedStructuredQueries,
                ),
            ).flatten()

        assertThat(stale)
            .describedAs("registry entries no tenant route uses (remove them)")
            .isEmpty()
    }

    @Test
    fun `every path-variable kind override names a route with that path variable`() {
        val stale =
            SegregationRegistry.PATH_VARIABLE_KIND_OVERRIDES.keys.filterNot { key ->
                val routeKey = key.substringBefore('|')
                val variable = key.substringAfter('|').removeSurrounding("{", "}")
                routes.any { it.key == routeKey && variable in it.pathVariables }
            }

        assertThat(stale)
            .describedAs(
                "PATH_VARIABLE_KIND_OVERRIDES entries naming no route with that path variable " +
                    "(remove them)",
            ).isEmpty()
    }

    @Test
    fun `every own-id controlled lookup names a route with a body of that kind`() {
        val stale =
            SegregationRegistry.OWN_ID_CONTROLLED_LOOKUPS
                .filterNot { (routeKey, kinds) ->
                    kinds.all { kind ->
                        documentedRoutes.any { (route, _) ->
                            route.key == routeKey &&
                                RouteShape.allOf(index, route).any { shape ->
                                    val template = shape.template.orEmpty()
                                    ProbeRequestFactory.placeholdersOf(template).contains(kind)
                                }
                        }
                    }
                }.keys

        assertThat(stale)
            .describedAs(
                "OWN_ID_CONTROLLED_LOOKUPS entries naming no route with a body of that kind " +
                    "(remove them)",
            ).isEmpty()
    }

    private fun assertSameKeys(
        found: Set<String>,
        expected: Set<String>,
        registry: String,
    ) {
        assertThat(found - expected)
            .describedAs("routes missing from SegregationRegistry.$registry")
            .isEmpty()
        assertThat(expected - found)
            .describedAs("SegregationRegistry.$registry entries with no such route (remove them)")
            .isEmpty()
    }

    private fun staleEntries(
        name: String,
        keys: Set<String>,
        used: Set<String>,
    ): List<String> = (keys - used).map { "$name: $it" }
}
