package com.finaxis.platform.common.transitions

import io.namastack.outbox.annotation.OutboxHandler
import org.springframework.aot.hint.BindingReflectionHintsRegistrar
import org.springframework.aot.hint.ExecutableMode
import org.springframework.aot.hint.RuntimeHints
import org.springframework.aot.hint.RuntimeHintsRegistrar

/**
 * Tells the native image what the outbox reaches in [handlers] by reflection: each handler method,
 * and its event, stored as JSON when the transaction commits and read back on dispatch. Without
 * the event's metadata it is written as `{}`, which no later release can repair.
 */
open class OutboxHandlerHints(
    private val handlers: Class<*>,
) : RuntimeHintsRegistrar {
    private val bindings = BindingReflectionHintsRegistrar()

    override fun registerHints(
        hints: RuntimeHints,
        classLoader: ClassLoader?,
    ) {
        handlers.declaredMethods
            .filter { it.isAnnotationPresent(OutboxHandler::class.java) }
            .forEach { method ->
                hints.reflection().registerMethod(method, ExecutableMode.INVOKE)
                method.parameterTypes
                    .filter(OutboxEvent::class.java::isAssignableFrom)
                    .forEach { bindings.registerReflectionHints(hints.reflection(), it) }
            }
    }
}
