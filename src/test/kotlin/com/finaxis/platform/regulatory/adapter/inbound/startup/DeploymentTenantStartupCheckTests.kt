package com.finaxis.platform.regulatory.adapter.inbound.startup

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.regulatory.application.deployment.DeploymentTenantReport
import com.finaxis.platform.regulatory.application.deployment.DeploymentTenantStore
import com.finaxis.platform.regulatory.application.deployment.TenantGroup
import com.finaxis.platform.regulatory.config.DeploymentCheckMode
import com.finaxis.platform.regulatory.config.DeploymentMarketsProperties
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessResourceFailureException
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.jooq.exception.DataAccessException as JooqDataAccessException

/**
 * The two start-up checks against a fake store (#514): each mode, each half, `OFF` never reads,
 * a database error under each mode, and the lines' content (ids and counts, never a tenant code).
 */
class DeploymentTenantStartupCheckTests {
    @Test
    fun `both OFF never reads the store`() {
        val store = FakeStore(groups = listOf(TenantGroup("QM", "ACTIVE", 1)))

        val outcome = start(store, DeploymentCheckMode.OFF, DeploymentCheckMode.OFF)

        assertNull(outcome.failure)
        assertEquals(0, store.reads, "an opted-out deployment reads nothing")
        assertTrue(outcome.events.isEmpty())
    }

    @Test
    fun `a clean deployment starts silently`() {
        val outcome = start(FakeStore(), DeploymentCheckMode.FAIL, DeploymentCheckMode.FAIL)

        assertNull(outcome.failure)
        assertTrue(outcome.events.isEmpty())
    }

    @Test
    fun `FAIL refuses a live tenant outside the markets and the message names the rest`() {
        val id = uuidV7()
        val store =
            FakeStore(groups = listOf(TenantGroup("KE", "ACTIVE", 1)), outsideIds = listOf(id))

        val outcome = start(store, DeploymentCheckMode.FAIL, DeploymentCheckMode.OFF)

        val message = outcome.failure?.message.orEmpty()
        assertTrue(outcome.failure is IllegalStateException, "refused: $message")
        assertTrue("finaxis.deployment.market-check" in message, message)
        assertTrue("KE ACTIVE: 1" in message, message)
        assertTrue("[QM]" in message, message)
        assertTrue(id.toString() in message, message)
        assertTrue("country-deployments.md" in message, message)
        assertTrue("\"Start-up checks\"" in message, message)
        assertTrue("market-check=WARN or OFF overrides" in message, message)
    }

    @Test
    fun `WARN logs the same refusal at ERROR and starts`() {
        val store = FakeStore(groups = listOf(TenantGroup("KE", "ACTIVE", 1)))

        val warn = start(store, DeploymentCheckMode.WARN, DeploymentCheckMode.OFF)

        assertNull(warn.failure)
        val error = warn.events.single { it.level == Level.ERROR }
        assertTrue("KE ACTIVE: 1" in error.formattedMessage, error.formattedMessage)
        assertTrue("market-check" in error.formattedMessage, error.formattedMessage)
    }

    @Test
    fun `a warned-only tenant never refuses`() {
        val store = FakeStore(groups = listOf(TenantGroup("KE", "DRAFT", 2)))

        val outcome = start(store, DeploymentCheckMode.FAIL, DeploymentCheckMode.OFF)

        assertNull(outcome.failure)
        val warning = outcome.events.single { it.level == Level.WARN }
        assertTrue("KE DRAFT: 2" in warning.formattedMessage, warning.formattedMessage)
        assertTrue("not live" in warning.formattedMessage, warning.formattedMessage)
    }

    @Test
    fun `the binding half warns by default and refuses under FAIL`() {
        val id = uuidV7()
        val store = FakeStore(unbound = 1, unboundIds = listOf(id))

        val warned = start(store, DeploymentCheckMode.OFF, DeploymentCheckMode.WARN)
        assertNull(warned.failure)
        val line = warned.events.single { it.level == Level.WARN }.formattedMessage
        assertTrue("1 active or suspended tenant(s)" in line, line)
        assertTrue(id.toString() in line, line)
        assertTrue("POST /api/v1/platform/tenants/{tenant_id}/regulatory-bindings" in line, line)

        val refused = start(store, DeploymentCheckMode.OFF, DeploymentCheckMode.FAIL)
        val message = refused.failure?.message.orEmpty()
        assertTrue("binding-check" in message, message)
        assertTrue(id.toString() in message, message)
    }

    @Test
    fun `a database error refuses under FAIL with the class name only`() {
        val store = FakeStore(failure = DataAccessResourceFailureException("secret-text"))

        val outcome = start(store, DeploymentCheckMode.FAIL, DeploymentCheckMode.OFF)

        val message = outcome.failure?.message.orEmpty()
        assertTrue("DataAccessResourceFailureException" in message, message)
        assertFalse("secret-text" in message, message)
    }

    @Test
    fun `a database error under WARN is logged and the start goes on`() {
        val store = FakeStore(failure = DataAccessResourceFailureException("secret-text"))

        val outcome = start(store, DeploymentCheckMode.WARN, DeploymentCheckMode.WARN)

        assertNull(outcome.failure)
        val lines = outcome.events.map { it.formattedMessage }
        assertTrue(lines.isNotEmpty(), "the failure is logged")
        assertTrue(lines.all { "secret-text" !in it }, lines.toString())
        assertTrue(lines.any { "DataAccessResourceFailureException" in it }, lines.toString())
    }

    @Test
    fun `a jOOQ database error refuses under FAIL with the class name only`() {
        val store = FakeStore(failure = JooqDataAccessException("secret-text"))

        val outcome = start(store, DeploymentCheckMode.FAIL, DeploymentCheckMode.OFF)

        val message = outcome.failure?.message.orEmpty()
        assertTrue(outcome.failure is IllegalStateException, message)
        assertTrue("DataAccessException" in message, message)
        assertFalse("secret-text" in message, message)
    }

    @Test
    fun `a jOOQ database error under WARN is logged and the start goes on`() {
        val store = FakeStore(failure = JooqDataAccessException("secret-text"))

        val outcome = start(store, DeploymentCheckMode.OFF, DeploymentCheckMode.WARN)

        assertNull(outcome.failure)
        val lines = outcome.events.map { it.formattedMessage }
        assertTrue(lines.any { "DataAccessException" in it }, lines.toString())
        assertTrue(lines.all { "secret-text" !in it }, lines.toString())
    }

    @Test
    fun `the log lines carry the sample ids and counts`() {
        val ids = listOf(uuidV7(), uuidV7())
        val store =
            FakeStore(
                groups = listOf(TenantGroup("QM", "ACTIVE", 1), TenantGroup("QM", "DRAFT", 1)),
                outsideIds = listOf(ids[0]),
                unbound = 1,
                unboundIds = listOf(ids[1]),
            )

        val outcome = start(store, DeploymentCheckMode.WARN, DeploymentCheckMode.WARN)

        val text = outcome.events.map { it.formattedMessage }
        assertTrue(text.size >= 3, "the warnings were logged: $text")
        assertTrue(text.any { ids[0].toString() in it }, text.toString())
        assertTrue(text.any { ids[1].toString() in it }, text.toString())
    }

    private class Outcome(
        val failure: Throwable?,
        val events: List<ILoggingEvent>,
    )

    private fun start(
        store: FakeStore,
        marketCheck: DeploymentCheckMode,
        bindingCheck: DeploymentCheckMode,
    ): Outcome {
        val properties = DeploymentMarketsProperties(listOf("QM"), marketCheck, bindingCheck)
        val report = DeploymentTenantReport(store, properties)
        val check = DeploymentTenantStartupCheck(report, properties)
        val logger = LoggerFactory.getLogger(DeploymentTenantStartupCheck::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>()
        appender.start()
        logger.addAppender(appender)
        return try {
            val failure = runCatching { check.afterSingletonsInstantiated() }.exceptionOrNull()
            Outcome(failure, appender.list.filter { it.level.isGreaterOrEqual(Level.WARN) })
        } finally {
            logger.detachAppender(appender)
        }
    }

    private class FakeStore(
        private val groups: List<TenantGroup> = emptyList(),
        private val unbound: Long = 0,
        private val outsideIds: List<UUID> = emptyList(),
        private val unboundIds: List<UUID> = emptyList(),
        private val failure: RuntimeException? = null,
    ) : DeploymentTenantStore {
        var reads = 0

        override fun countOutside(markets: Set<String>): List<TenantGroup> {
            reads++
            failure?.let { throw it }
            return groups
        }

        override fun sampleOutside(
            markets: Set<String>,
            statuses: Set<String>,
            limit: Int,
        ): List<UUID> {
            reads++
            return outsideIds
        }

        override fun countUnbound(statuses: Set<String>): Long {
            reads++
            failure?.let { throw it }
            return unbound
        }

        override fun sampleUnbound(
            statuses: Set<String>,
            limit: Int,
        ): List<UUID> {
            reads++
            return unboundIds
        }
    }
}
