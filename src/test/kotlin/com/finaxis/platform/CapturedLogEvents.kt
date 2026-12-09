package com.finaxis.platform

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender

/**
 * A copy of the events a [ListAppender] has captured so far, safe to take while other threads log.
 *
 * `ListAppender` appends to a plain `ArrayList` inside `AppenderBase.doAppend`, which holds the
 * appender's own monitor. On the root logger of a running context, a scheduler, a pool or a broker
 * thread can log while a test reads, and iterating `list` without that monitor then fails with
 * `ConcurrentModificationException`. Reading under the same monitor waits for the append instead.
 */
fun ListAppender<ILoggingEvent>.snapshot(): List<ILoggingEvent> =
    synchronized(this) { list.toList() }

/** Discards the captured events under the monitor [snapshot] reads under. */
fun ListAppender<ILoggingEvent>.clearEvents() {
    synchronized(this) { list.clear() }
}
