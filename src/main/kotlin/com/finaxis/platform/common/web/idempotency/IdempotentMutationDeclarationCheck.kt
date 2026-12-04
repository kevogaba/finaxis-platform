package com.finaxis.platform.common.web.idempotency

import org.springframework.beans.factory.ListableBeanFactory
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.core.annotation.AnnotatedElementUtils
import org.springframework.stereotype.Component
import org.springframework.util.ClassUtils
import org.springframework.util.ReflectionUtils
import org.springframework.web.bind.annotation.RestController

/**
 * Refuses to start while an [IdempotentMutation] route is declared against the wrong transaction
 * boundary (#388, ADR 0025), instead of failing on its first request or, worse, running at the
 * database default isolation:
 *
 * - a route declaring a non-default [IdempotencyTransactionMode] needs an
 *   [IdempotencyTransactionBoundary] registered for that mode;
 * - a route in a module that owns a boundary ([IdempotencyTransactionBoundary.modulePackage])
 *   must declare that boundary's mode: for accounting, every write is `SERIALIZABLE`, and the
 *   `DEFAULT` transaction would silently drop the isolation its services require.
 *
 * It reads the `@RestController` beans of the context once every singleton exists, so it sees the
 * routes the application will actually serve, test-only ones included. `common` names no module:
 * the module rule comes from the boundaries the modules register. A bean, not a property: no
 * configuration key in Spring Boot or Spring MVC relates a handler's annotation to a bean.
 */
@Component
class IdempotentMutationDeclarationCheck(
    private val beans: ListableBeanFactory,
    private val boundaries: List<IdempotencyTransactionBoundary>,
) : SmartInitializingSingleton {
    /** Checks every idempotent route once per start; see the class KDoc. */
    override fun afterSingletonsInstantiated() {
        val problems = routes().mapNotNull { (route, mode) -> problemOf(route, mode) }
        check(problems.isEmpty()) {
            "@IdempotentMutation routes declared against the wrong transaction boundary " +
                "(ADR 0025): " + problems.sorted().joinToString("; ")
        }
    }

    private fun routes(): List<Pair<String, IdempotencyTransactionMode>> =
        beans
            .getBeanNamesForAnnotation(RestController::class.java)
            .mapNotNull { beans.getType(it) }
            .map(ClassUtils::getUserClass)
            .distinct()
            .flatMap { type ->
                ReflectionUtils.getUniqueDeclaredMethods(type).mapNotNull { method ->
                    AnnotatedElementUtils
                        .findMergedAnnotation(method, IdempotentMutation::class.java)
                        ?.let { "${type.name}.${method.name}" to it.transaction }
                }
            }

    private fun problemOf(
        route: String,
        mode: IdempotencyTransactionMode,
    ): String? {
        if (mode != IdempotencyTransactionMode.DEFAULT && boundaries.none { it.mode == mode }) {
            return "$route declares $mode, which no IdempotencyTransactionBoundary serves"
        }
        val owner =
            boundaries.firstOrNull { route.startsWith(it.modulePackage + ".") } ?: return null
        return if (mode == owner.mode) {
            null
        } else {
            "$route is in ${owner.modulePackage}, whose routes run in ${owner.mode}, " +
                "but declares $mode"
        }
    }
}
