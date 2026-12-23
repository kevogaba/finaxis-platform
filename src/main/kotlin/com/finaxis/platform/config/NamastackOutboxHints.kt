package com.finaxis.platform.config

import org.springframework.aot.hint.MemberCategory
import org.springframework.aot.hint.RuntimeHints
import org.springframework.aot.hint.RuntimeHintsRegistrar

/**
 * Registers what the Namastack outbox reaches reflectively.
 *
 * Every gap here fails the same quiet way: the application starts, `/actuator/health` reports `UP`,
 * and the outbox stops draining while nothing else looks wrong. That is why the native image is
 * verified against a write path that publishes an event rather than against startup alone.
 *
 * The handlers and the events they take are registered by the module that declares them. What is
 * left here is the library's own:
 *
 * - **The background tasks.** Both outbox lifecycle beans hand their work to a `TaskScheduler` on
 *   start-up, and Spring runs each tick through a reflective `ScheduledMethodRunnable`. Spring AOT
 *   registers the scheduled work it can find by walking bean definitions, which needs the bean's
 *   concrete type, and both beans are declared by an interface instead.
 */
class NamastackOutboxHints : RuntimeHintsRegistrar {
    override fun registerHints(
        hints: RuntimeHints,
        classLoader: ClassLoader?,
    ) {
        REFLECTIVELY_INVOKED_TYPES.keys.forEach { type ->
            hints.reflection().registerTypeIfPresent(
                classLoader,
                type,
                MemberCategory.INVOKE_DECLARED_METHODS,
            )
        }
    }

    internal companion object {
        /** Type to a method on it that the outbox invokes reflectively rather than through code. */
        val REFLECTIVELY_INVOKED_TYPES =
            mapOf(
                "io.namastack.outbox.OutboxProcessingScheduler" to "process",
                "io.namastack.outbox.instance.OutboxInstanceRegistry" to
                    "performHeartbeatAndCleanup",
            )
    }
}
