package com.finaxis.platform.lifecycle.adapter.inbound.outbox

import com.finaxis.platform.common.transitions.OutboxHandlerHints

/** The native image's metadata for [LifecycleOutboxHandlers] and the events they take. */
class LifecycleOutboxHints : OutboxHandlerHints(LifecycleOutboxHandlers::class.java)
