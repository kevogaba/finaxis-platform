package com.finaxis.platform.segregation

import com.finaxis.platform.architecture.ProductionClasses
import com.finaxis.platform.common.web.idempotency.BodyCarriedRead
import org.springframework.http.HttpMethod
import org.springframework.util.ClassUtils
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping

/** Where a route sits, by its path (decision J). */
enum class RouteScope { TENANT, PLATFORM, AUTH, INFRASTRUCTURE }

/**
 * One handler method and HTTP method. [pattern] is the mapping as Spring holds it, with the
 * leading slash and `/api/{version}` (`ApiVersioningConfiguration`); [key] is
 * `"<METHOD> <pattern>"`. [controller] is the handler's fully qualified user class, so two
 * controllers with one simple name stay apart; [handler] is `"<simple name>#<method>"` for reading.
 */
data class RouteInfo(
    val method: HttpMethod,
    val pattern: String,
    val controller: String,
    val handler: String,
    val scope: RouteScope,
    val pathVariables: List<String>,
    val bodyCarriedRead: Boolean = false,
) {
    /** A `GET`, or a `POST` marked `@BodyCarriedRead`: probed as a read. */
    val isRead: Boolean get() = method == HttpMethod.GET || bodyCarriedRead

    /** The registry key of this route: its method and its pattern. */
    val key: String get() = "${method.name()} $pattern"
}

/** Reads every route of the application's handler mapping (decision J). */
object SegregationRouteInventory {
    private val VARIABLE = Regex("\\{([^}:]+)")

    private val productionNames: Set<String> by lazy {
        ProductionClasses.all.map { it.name }.toSet()
    }

    /** The production filter: `ProductionClasses.all` names the handler's user class. */
    val production: (Class<*>) -> Boolean = { type -> type.name in productionNames }

    /** Every route of [mapping] whose handler's user class passes [include], sorted by key. */
    fun collect(
        mapping: RequestMappingHandlerMapping,
        include: (Class<*>) -> Boolean,
    ): List<RouteInfo> =
        mapping.handlerMethods
            .flatMap { (info, handlerMethod) ->
                val type = ClassUtils.getUserClass(handlerMethod.beanType)
                if (!include(type)) {
                    emptyList()
                } else {
                    val handler = "${type.simpleName}#${handlerMethod.method.name}"
                    val patterns = requireNotNull(info.pathPatternsCondition).patternValues
                    patterns.flatMap { pattern ->
                        info.methodsCondition.methods.map { method ->
                            RouteInfo(
                                method = HttpMethod.valueOf(method.name),
                                pattern = pattern,
                                controller = type.name,
                                handler = handler,
                                scope = scopeOf(pattern),
                                pathVariables = pathVariablesOf(pattern),
                                bodyCarriedRead =
                                    handlerMethod.hasMethodAnnotation(BodyCarriedRead::class.java),
                            )
                        }
                    }
                }
            }.sortedBy { it.key }

    /**
     * The scope of a pattern: infrastructure outside `api/`, then auth, platform or tenant. An
     * `api/` pattern without the `{version}` segment fails here, so an unversioned route can never
     * be scoped TENANT silently. [publishedPath] (the OpenAPI lookup) substitutes `v1` for that
     * segment, so the published path of every route is `/api/v1/...`; this rule does not depend on
     * the version it is published under.
     */
    private fun scopeOf(pattern: String): RouteScope {
        val segments = pattern.removePrefix("/").split("/")
        return when {
            segments.firstOrNull() != "api" -> {
                RouteScope.INFRASTRUCTURE
            }

            else -> {
                require(segments.getOrNull(1) == VERSION_VARIABLE_SEGMENT) {
                    "$pattern is under api/ without the {version} segment"
                }
                when (segments.getOrNull(2)) {
                    "auth" -> RouteScope.AUTH
                    "platform" -> RouteScope.PLATFORM
                    else -> RouteScope.TENANT
                }
            }
        }
    }

    /** The `{name}` tokens of [pattern] except the API version. */
    private fun pathVariablesOf(pattern: String): List<String> =
        VARIABLE
            .findAll(pattern)
            .map { it.groupValues[1] }
            .filter { it != VERSION_VARIABLE }
            .toList()

    private const val VERSION_VARIABLE = "version"
    private const val VERSION_VARIABLE_SEGMENT = "{$VERSION_VARIABLE}"
}
