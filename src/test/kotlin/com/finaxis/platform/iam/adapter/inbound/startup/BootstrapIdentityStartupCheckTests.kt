package com.finaxis.platform.iam.adapter.inbound.startup

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.iam.application.port.outbound.ActiveBootstrapMembership
import com.finaxis.platform.iam.application.port.outbound.BootstrapIdentityStore
import com.finaxis.platform.iam.config.BootstrapIdentityCheckProperties
import com.finaxis.platform.iam.config.BootstrapIdentityCheckProperties.Mode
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
 * The bootstrap identity start-up check against a fake store (#477): each mode, `OFF` never reads,
 * the findings' content (handles, organisation ids and counts, never an email or a tenant code),
 * and a database error under each mode, which names the exception's class and never its text.
 */
class BootstrapIdentityStartupCheckTests {
    @Test
    fun `OFF never calls the store and logs nothing`() {
        val store = FakeStore(failure = IllegalStateException("store must not be read"))

        val outcome = start(store, Mode.OFF)

        assertNull(outcome.failure)
        assertEquals(0, store.reads, "an opted-out environment reads nothing")
        assertTrue(outcome.events.isEmpty())
    }

    @Test
    fun `FAIL refuses one finding and names the handle, the organisation and the runbook`() {
        val store = FakeStore(memberships = listOf(checker(ORGANISATION)))

        val outcome = start(store, Mode.FAIL)

        val message = outcome.failure?.message.orEmpty()
        assertTrue(outcome.failure is IllegalStateException, "refused: $message")
        assertTrue("1 bootstrap identity membership(s) are ACTIVE" in message, message)
        assertTrue("local.checker in organisation $ORGANISATION" in message, message)
        assertTrue("finaxis.security.bootstrap-identity-check=WARN or OFF" in message, message)
        assertTrue("production-hardening.md" in message, message)
        assertTrue("\"Bootstrap identities\"" in message, message)
    }

    @Test
    fun `WARN logs two findings as one ERROR line and starts`() {
        val store = FakeStore(memberships = listOf(admin(ORGANISATION), checker(ORGANISATION)))

        val outcome = start(store, Mode.WARN)

        assertNull(outcome.failure)
        val errors = outcome.events.filter { it.level == Level.ERROR }
        assertEquals(1, errors.size, "exactly one ERROR line: ${outcome.events}")
        val line = errors.single().formattedMessage
        assertTrue("2 bootstrap identity membership(s) are ACTIVE" in line, line)
        assertTrue("local.admin in organisation $ORGANISATION" in line, line)
        assertTrue("local.checker in organisation $ORGANISATION" in line, line)
        assertTrue("finaxis.security.bootstrap-identity-check=WARN or OFF" in line, line)
    }

    @Test
    fun `a PLATFORM organisation membership counts in the finding`() {
        val store = FakeStore(memberships = listOf(admin(PLATFORM)))

        val outcome = start(store, Mode.FAIL)

        val message = outcome.failure?.message.orEmpty()
        assertTrue("local.admin in organisation $PLATFORM" in message, message)
    }

    @Test
    fun `FAIL and WARN with no finding neither refuse nor log`() {
        listOf(Mode.FAIL, Mode.WARN).forEach { mode ->
            val outcome = start(FakeStore(), mode)

            assertNull(outcome.failure, "$mode with no finding")
            assertTrue(outcome.events.isEmpty(), "$mode with no finding logs nothing")
        }
    }

    @Test
    fun `the store is asked for exactly the two bootstrap identities`() {
        val store = FakeStore()

        start(store, Mode.FAIL)

        assertEquals(BOOTSTRAP_USER_IDS, store.askedFor)
    }

    @Test
    fun `a Spring database error under FAIL refuses with the class name and without the host`() {
        val store = FakeStore(failure = DataAccessResourceFailureException("host db-1 refused"))

        val outcome = start(store, Mode.FAIL)

        val message = outcome.failure?.message.orEmpty()
        assertTrue(outcome.failure is IllegalStateException, message)
        assertTrue("DataAccessResourceFailureException" in message, message)
        assertTrue(
            "finaxis.security.bootstrap-identity-check cannot be checked" in message,
            message,
        )
        assertFalse("db-1" in message, message)
    }

    @Test
    fun `a Spring database error under WARN logs one WARN line without the host and starts`() {
        val store = FakeStore(failure = DataAccessResourceFailureException("host db-1 refused"))

        val outcome = start(store, Mode.WARN)

        assertNull(outcome.failure)
        val warnings = outcome.events.filter { it.level == Level.WARN }
        assertEquals(1, warnings.size, "one WARN line: ${outcome.events}")
        val line = warnings.single().formattedMessage
        assertTrue("DataAccessResourceFailureException" in line, line)
        assertFalse("db-1" in line, line)
        assertTrue(outcome.events.none { it.level == Level.ERROR })
    }

    @Test
    fun `a jOOQ database error under FAIL refuses with the class name and without its text`() {
        val store = FakeStore(failure = JooqDataAccessException("secret-text"))

        val outcome = start(store, Mode.FAIL)

        val message = outcome.failure?.message.orEmpty()
        assertTrue(outcome.failure is IllegalStateException, message)
        assertTrue("DataAccessException" in message, message)
        assertFalse("secret-text" in message, message)
    }

    @Test
    fun `a jOOQ database error under WARN logs one WARN line without its text and starts`() {
        val store = FakeStore(failure = JooqDataAccessException("secret-text"))

        val outcome = start(store, Mode.WARN)

        assertNull(outcome.failure)
        val warnings = outcome.events.filter { it.level == Level.WARN }
        assertEquals(1, warnings.size, "one WARN line: ${outcome.events}")
        assertTrue("DataAccessException" in warnings.single().formattedMessage)
        assertFalse("secret-text" in warnings.single().formattedMessage)
    }

    private class Outcome(
        val failure: Throwable?,
        val events: List<ILoggingEvent>,
    )

    private fun start(
        store: FakeStore,
        mode: Mode,
    ): Outcome {
        val check =
            BootstrapIdentityStartupCheck(
                store,
                BootstrapIdentityCheckProperties(bootstrapIdentityCheck = mode),
            )
        val logger = LoggerFactory.getLogger(BootstrapIdentityStartupCheck::class.java) as Logger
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
        private val memberships: List<ActiveBootstrapMembership> = emptyList(),
        private val failure: RuntimeException? = null,
    ) : BootstrapIdentityStore {
        var reads = 0
        var askedFor: Set<UUID>? = null

        override fun activeMemberships(userIds: Set<UUID>): List<ActiveBootstrapMembership> {
            reads++
            askedFor = userIds
            failure?.let { throw it }
            return memberships
        }
    }

    private companion object {
        val ADMIN_USER: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
        val CHECKER_USER: UUID = UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddd01")
        val BOOTSTRAP_USER_IDS: Set<UUID> = setOf(ADMIN_USER, CHECKER_USER)
        const val ORGANISATION = "22222222-2222-2222-2222-222222222222"
        const val PLATFORM = "00000000-0000-0000-0000-000000000000"

        fun admin(organisation: String) =
            ActiveBootstrapMembership(
                membershipId = uuidV7(),
                organisationId = UUID.fromString(organisation),
                userId = ADMIN_USER,
            )

        fun checker(organisation: String) =
            ActiveBootstrapMembership(
                membershipId = uuidV7(),
                organisationId = UUID.fromString(organisation),
                userId = CHECKER_USER,
            )
    }
}
