package com.finaxis.platform.lifecycle.adapter.inbound.outbox

import com.finaxis.platform.common.transitions.OutboxEvent
import io.namastack.outbox.annotation.OutboxHandler
import org.springframework.aot.hint.BindingReflectionHintsRegistrar
import org.springframework.aot.hint.ExecutableMode
import org.springframework.aot.hint.RuntimeHints
import org.springframework.aot.hint.RuntimeHintsRegistrar

/**
 * Tells the native image what the outbox reaches by reflection: each handler method, and its event,
 * stored as JSON when the transaction commits and read back on dispatch. Without the event's
 * metadata it is written as `{}`, which no later release can repair.
 */
class LifecycleOutboxHints : RuntimeHintsRegistrar {
    private val bindings = BindingReflectionHintsRegistrar()

    override fun registerHints(
        hints: RuntimeHints,
        classLoader: ClassLoader?,
    ) {
        LifecycleOutboxHandlers::class.java.declaredMethods
            .filter { it.isAnnotationPresent(OutboxHandler::class.java) }
            .forEach { method ->
                hints.reflection().registerMethod(method, ExecutableMode.INVOKE)
                method.parameterTypes
                    .filter(OutboxEvent::class.java::isAssignableFrom)
                    .forEach { bindings.registerReflectionHints(hints.reflection(), it) }
            }
    }
}
