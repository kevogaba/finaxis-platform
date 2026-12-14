package com.finaxis.platform

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.LoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class CapturedLogEventsTests {
    private val context = LoggerContext()
    private val logger = context.getLogger("captured-log-events")
    private val appender = ListAppender<ILoggingEvent>().apply { start() }

    @Test
    fun `a snapshot taken while another thread logs never fails`() {
        val stop = AtomicBoolean(false)
        val started = CountDownLatch(1)
        val writer =
            thread(name = "captured-log-events-writer") {
                started.countDown()
                while (!stop.get()) {
                    appender.doAppend(event())
                    if (appender.list.size > MAX_EVENTS) appender.clearEvents()
                }
            }
        started.await()
        try {
            repeat(SNAPSHOTS) { appender.snapshot().forEach { event -> event.formattedMessage } }
        } finally {
            stop.set(true)
            writer.join()
        }
    }

    @Test
    fun `a snapshot is a copy that later events and a clear leave alone`() {
        appender.doAppend(event())
        val before = appender.snapshot()
        appender.doAppend(event())
        appender.clearEvents()

        assertEquals(1, before.size)
        assertTrue(appender.snapshot().isEmpty())
    }

    private fun event(): ILoggingEvent =
        LoggingEvent(javaClass.name, logger, Level.INFO, "captured", null, null)

    private companion object {
        const val SNAPSHOTS = 20_000
        const val MAX_EVENTS = 500
    }
}
