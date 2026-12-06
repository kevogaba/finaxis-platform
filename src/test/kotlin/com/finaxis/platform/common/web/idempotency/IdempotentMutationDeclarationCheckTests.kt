package com.finaxis.platform.common.web.idempotency

import com.finaxis.platform.accounting.config.AccountingProperties
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.assertj.AssertableApplicationContext
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [IdempotentMutationDeclarationCheck] (#388): a context whose `@IdempotentMutation` routes are
 * declared against the wrong transaction boundary does not start, and one whose routes match
 * does.
 *
 * Each case refreshes a context holding the check, the routes and the boundaries under test. The
 * routes are nested here, so component scanning in the application's own tests never registers
 * them. "Module" is this package for the boundary that governs it, and accounting's for one that
 * does not (with one accounting bean registered, since a boundary must name a package that holds
 * a bean, #405).
 */
class IdempotentMutationDeclarationCheckTests {
    @Test
    fun `a SERIALIZABLE route with no boundary for it is refused`() {
        contextWith(SerializableRoute::class.java).run { context ->
            val message = refusal(context)
            assertTrue("SerializableRoute.mutate declares SERIALIZABLE" in message, message)
            assertTrue("no IdempotencyTransactionBoundary serves" in message, message)
        }
    }

    @Test
    fun `a DEFAULT route in the module that owns a boundary is refused`() {
        contextWith(DefaultRoute::class.java)
            .withBean(IdempotencyTransactionBoundary::class.java, { boundary(THIS_MODULE) })
            .run { context ->
                val message = refusal(context)
                assertTrue("DefaultRoute.mutate is in $THIS_MODULE" in message, message)
                assertTrue("run in SERIALIZABLE, but declares DEFAULT" in message, message)
            }
    }

    @Test
    fun `a SERIALIZABLE route in the boundary's module starts`() {
        contextWith(SerializableRoute::class.java)
            .withBean(IdempotencyTransactionBoundary::class.java, { boundary(THIS_MODULE) })
            .run { context -> assertNull(context.startupFailure) }
    }

    @Test
    fun `a DEFAULT route outside every boundary's module starts`() {
        contextWith(DefaultRoute::class.java)
            .withBean(IdempotencyTransactionBoundary::class.java, { boundary(OTHER_MODULE) })
            .withBean(AccountingProperties::class.java, { AccountingProperties() })
            .run { context -> assertNull(context.startupFailure) }
    }

    @Test
    fun `a boundary whose module package holds no bean is refused, naming the package`() {
        contextWith(PlainRoute::class.java)
            .withBean(IdempotencyTransactionBoundary::class.java, { boundary(MISSPELT_MODULE) })
            .run { context ->
                val message = refusal(context)
                assertTrue("names $MISSPELT_MODULE, which holds no bean" in message, message)
            }
    }

    @Test
    fun `a route without IdempotentMutation is not checked`() {
        contextWith(PlainRoute::class.java)
            .withBean(IdempotencyTransactionBoundary::class.java, { boundary(THIS_MODULE) })
            .run { context -> assertNull(context.startupFailure) }
    }

    private fun refusal(context: AssertableApplicationContext): String {
        val failure = assertNotNull(context.startupFailure, "the context must not start")
        return generateSequence<Throwable>(failure) { it.cause }.joinToString(" | ") {
            it.message.orEmpty()
        }
    }

    private fun contextWith(route: Class<*>): ApplicationContextRunner =
        ApplicationContextRunner()
            .withBean(IdempotentMutationDeclarationCheck::class.java)
            .withBean(route)

    private fun boundary(module: String): IdempotencyTransactionBoundary =
        object : IdempotencyTransactionBoundary {
            override val mode = IdempotencyTransactionMode.SERIALIZABLE
            override val modulePackage = module

            override fun execute(
                operation: String,
                work: () -> IdempotencyResponse,
            ): IdempotencyResponse = work()
        }

    /** A route that declares the `SERIALIZABLE` boundary. */
    @RestController
    class SerializableRoute {
        /** The mutation. */
        @PostMapping("/api/v1/declaration-check/serializable")
        @IdempotentMutation(
            scope = IdempotencyScopeKind.TENANT,
            transaction = IdempotencyTransactionMode.SERIALIZABLE,
        )
        fun mutate() = Unit
    }

    /** A route that leaves the transaction at its default. */
    @RestController
    class DefaultRoute {
        /** The mutation. */
        @PostMapping("/api/v1/declaration-check/default")
        @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
        fun mutate() = Unit
    }

    /** A route with no idempotent mutation at all. */
    @RestController
    class PlainRoute {
        /** Not a mutation the check governs. */
        @PostMapping("/api/v1/declaration-check/plain")
        fun mutate() = Unit
    }

    private companion object {
        val THIS_MODULE: String = IdempotentMutationDeclarationCheckTests::class.java.packageName
        const val OTHER_MODULE = "com.finaxis.platform.accounting"
        const val MISSPELT_MODULE = "com.finaxis.platform.acounting"
    }
}
