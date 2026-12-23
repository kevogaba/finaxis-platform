package com.finaxis.platform.common.transitions

/**
 * A fact a transition or a service announces inside the application. Each event is a class of its
 * own, and is published only while something consumes it (ADR 0063, decision 4): the transition
 * log and the audit row already record what happened.
 */
interface TransitionEvent

/**
 * An event with work to do after the transaction commits. It is written to the outbox in the
 * publishing transaction and dispatched, at least once, to the `@OutboxHandler` that takes its
 * class, so its class must keep reading the payloads already stored.
 *
 * It carries identifiers, never an email address, a name or an amount (ADR 0063, decision 16):
 * completed records stay in the database for a week, and a handler reads the current row anyway.
 */
interface OutboxEvent : TransitionEvent
