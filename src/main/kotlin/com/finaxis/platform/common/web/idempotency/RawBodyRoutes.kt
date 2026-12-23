package com.finaxis.platform.common.web.idempotency

import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.server.PathContainer
import org.springframework.stereotype.Component
import org.springframework.web.util.pattern.PathPatternParser

/**
 * Declares a mutation route whose body is raw bytes, with its own size limit.
 *
 * A module declares one as a bean. [pathPattern] is the route's full mapping, such as
 * `/api/{version}/things/{id}/content`. It is matched by path because the body filters run before
 * MVC picks a handler. The body is fingerprinted as its content type and SHA-256, not as JSON.
 */
data class RawBodyRoute(
    val method: String,
    val pathPattern: String,
    val maxBytes: Int,
) {
    init {
        require(method in IdempotencyKeyFilter.MUTATION_METHODS) {
            "A raw body route must be a mutation"
        }
        require(maxBytes in 1..IdempotencyProperties.MAXIMUM_REQUEST_BODY_BYTES) {
            "A raw body limit must be between 1 and " +
                "${IdempotencyProperties.MAXIMUM_REQUEST_BODY_BYTES} bytes"
        }
    }
}

/**
 * The one resolver of declared raw routes, shared by the body filters and the request hasher.
 *
 * [routes] has no default on purpose: a default makes Kotlin emit a no-argument constructor, which
 * Spring AOT picks, silently ignoring every declared route. With no route Spring injects an empty
 * list.
 */
@Component
class RawBodyRoutes(
    val routes: List<RawBodyRoute>,
) {
    private val patterns =
        routes.map { PathPatternParser.defaultInstance.parse(it.pathPattern) to it }

    /** The raw route [request] addresses, or null for an ordinary JSON route. */
    fun find(request: HttpServletRequest): RawBodyRoute? {
        val path = PathContainer.parsePath(request.requestURI.removePrefix(request.contextPath))
        return patterns
            .firstOrNull { (pattern, route) ->
                route.method == request.method && pattern.matches(path)
            }?.second
    }
}
