package com.finaxis.platform.common.web.idempotency

import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.stereotype.Component
import org.springframework.web.servlet.mvc.method.RequestMappingInfo
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping

/**
 * Refuses to start while a [RawBodyRoute] could reach a request that is not its own handler's. The
 * body filters match the raw pattern alone, before MVC ranks the mappings, so:
 *
 * - exactly one mutation mapping of the route's method declares its pattern, character for
 *   character (a misspelt pattern would silently keep the JSON limit and hashing);
 * - no other mutation mapping of that method, and no other raw route of it, shares a path with it.
 *
 * The overlap test errs on the side of refusing: any segment holding a variable or wildcard is
 * taken to match any segment.
 */
@Component
class RawBodyRouteDeclarationCheck(
    private val rawBodyRoutes: RawBodyRoutes,
    @Qualifier("requestMappingHandlerMapping")
    private val handlerMapping: ObjectProvider<RequestMappingHandlerMapping>,
) : SmartInitializingSingleton {
    /** Checks every declared raw route once per start. */
    override fun afterSingletonsInstantiated() {
        val mappings = handlerMapping.getIfAvailable()?.handlerMethods?.keys ?: return
        verify(rawBodyRoutes.routes, mappings)
    }

    /** The rule itself. */
    companion object {
        /** Throws [IllegalStateException] naming every route that breaks the rule. */
        fun verify(
            routes: List<RawBodyRoute>,
            mappings: Collection<RequestMappingInfo>,
        ) {
            val problems =
                routes.flatMapIndexed { index, route ->
                    mappingProblems(route, mappings) +
                        routes
                            .drop(index + 1)
                            .filter {
                                it.method == route.method &&
                                    overlap(it.pathPattern, route.pathPattern)
                            }.map { "${route.label()} overlaps raw route ${it.label()}" }
                }
            check(problems.isEmpty()) {
                "Raw body routes are ambiguous: " + problems.sorted().joinToString("; ")
            }
        }

        private fun mappingProblems(
            route: RawBodyRoute,
            mappings: Collection<RequestMappingInfo>,
        ): List<String> {
            // A mapping that names no method serves every method.
            val patterns =
                mappings
                    .filter { mapping ->
                        val methods = mapping.methodsCondition.methods
                        methods.isEmpty() || methods.any { it.name == route.method }
                    }.flatMap { it.patternValues }
            val (own, others) = patterns.partition { it == route.pathPattern }
            val missing =
                "${route.label()} is declared by ${own.size} mappings instead of one"
                    .takeIf { own.size != 1 }
            return listOfNotNull(missing) +
                others
                    .filter { overlap(it, route.pathPattern) }
                    .map { "${route.label()} overlaps the mapping $it" }
        }

        private fun RawBodyRoute.label(): String = "$method $pathPattern"

        private fun overlap(
            first: String,
            second: String,
        ): Boolean {
            val left = first.split('/')
            val right = second.split('/')
            val shared = left.zip(right)
            for ((a, b) in shared) {
                if (matchesRest(a) || matchesRest(b)) return true
                if (a != b && !isVariable(a) && !isVariable(b)) return false
            }
            return left.size == right.size ||
                left.drop(shared.size).any(::matchesRest) ||
                right.drop(shared.size).any(::matchesRest)
        }

        private fun matchesRest(segment: String): Boolean =
            segment == "**" || segment.startsWith("{*")

        private fun isVariable(segment: String): Boolean = segment.any { it in "{*?" }
    }
}
