package com.finaxis.platform.iam.adapter.inbound.startup

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.persistence.TransactionLockBound
import com.finaxis.platform.iam.application.authorization.PermissionCacheInvalidator
import com.finaxis.platform.iam.application.bootstrap.FirstPlatformAdministratorService
import com.finaxis.platform.iam.application.port.outbound.FirstPlatformAdministratorStore
import com.finaxis.platform.iam.application.port.outbound.IamAdministrationPersistence
import com.finaxis.platform.iam.config.FirstPlatformAdministratorProperties
import com.finaxis.platform.lifecycle.application.FoundationLifecycleService
import com.finaxis.platform.snapshot
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.any
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.slf4j.LoggerFactory
import org.springframework.boot.DefaultApplicationArguments
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.OAuth2ResourceServerProperties
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.transaction.CannotCreateTransactionException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.jooq.exception.DataAccessException as JooqDataAccessException

/**
 * The runner's own behaviour (#719): an empty setting reads nothing, a setting that is not one or
 * two subjects is refused before any collaborator is called and is never echoed, and no failure
 * stops the start or logs a message.
 */
class FirstPlatformAdministratorProvisionerTests {
    private val service = mock<FirstPlatformAdministratorService>()

    @ParameterizedTest
    @ValueSource(strings = ["", "   "])
    fun `an empty setting never calls the service`(value: String) {
        assertTrue(run(service, value).isEmpty())
        verifyNoInteractions(service)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "admin@example.test",
            "A1111111-7190-4000-8000-000000000001",
            "a1111111-7190-4000-8000-000000000001,",
            "a1111111-7190-4000-8000-000000000001,a1111111-7190-4000-8000-000000000001",
            "a1111111-7190-4000-8000-000000000001,a1111111-7190-4000-8000-000000000002," +
                "a1111111-7190-4000-8000-000000000003",
            "1-2-3-4-5",
        ],
    )
    fun `an unusable setting is refused without its value and touches nothing`(value: String) {
        val collaborators = Collaborators()

        val events = run(collaborators.service(), value)

        assertEquals(Level.ERROR, events.single().level)
        val line = events.single().formattedMessage
        assertTrue("INVALID_SETTING" in line, line)
        assertFalse(value.substringBefore(',') in line, line)
        collaborators.verifyUntouched()
    }

    @Test
    fun `a failure of any kind starts, and logs the class name only`() {
        listOf(
            DataAccessResourceFailureException(SECRET),
            JooqDataAccessException(SECRET),
            CannotCreateTransactionException(SECRET),
            IllegalStateException(SECRET),
        ).forEach { failure ->
            val failing = mock<FirstPlatformAdministratorService>()
            doThrow(failure).whenever(failing).provision(any())

            val events = run(failing, "a1111111-7190-4000-8000-000000000001")

            val line = events.single().formattedMessage
            assertEquals(Level.ERROR, events.single().level)
            assertTrue(failure.javaClass.simpleName in line, line)
            assertFalse(SECRET in line, line)
            assertEquals(null, events.single().throwableProxy)
        }
    }

    private fun run(
        service: FirstPlatformAdministratorService,
        subjects: String,
    ): List<ILoggingEvent> {
        val provisioner =
            FirstPlatformAdministratorProvisioner(
                service,
                FirstPlatformAdministratorProperties(subjects),
                OAuth2ResourceServerProperties(),
                "finaxis",
            )
        val logger =
            LoggerFactory.getLogger(FirstPlatformAdministratorProvisioner::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>()
        appender.start()
        logger.addAppender(appender)
        return try {
            provisioner.run(DefaultApplicationArguments())
            appender.snapshot()
        } finally {
            logger.detachAppender(appender)
        }
    }

    /** A real service over mocks, so that its validation is the thing under test. */
    private class Collaborators {
        private val store = mock<FirstPlatformAdministratorStore>()
        private val administration = mock<IamAdministrationPersistence>()
        private val lifecycle = mock<FoundationLifecycleService>()
        private val lockBound = mock<TransactionLockBound>()
        private val audit = mock<AuditService>()
        private val cache = mock<PermissionCacheInvalidator>()

        fun service() =
            FirstPlatformAdministratorService(
                store,
                administration,
                lifecycle,
                lockBound,
                audit,
                cache,
            )

        fun verifyUntouched() =
            verifyNoInteractions(store, administration, lifecycle, lockBound, audit, cache)
    }

    private companion object {
        const val SECRET = "secret-text a1111111-7190-4000-8000-000000000001"
    }
}
