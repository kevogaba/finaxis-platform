package com.finaxis.platform.notifications.adapter.outbound.jobrunr

import com.finaxis.platform.common.audit.AuditEvent
import com.finaxis.platform.common.audit.AuditEventRepository
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.integration.IntegrationFailureKind
import com.finaxis.platform.common.jobs.JobFailureException
import com.finaxis.platform.common.jobs.JobStepGuard
import com.finaxis.platform.common.jobs.ThreadLocalJobAttempts
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.notifications.application.port.outbound.WelcomeEmailRecipient
import com.finaxis.platform.notifications.application.port.outbound.WelcomeEmailRecipientDirectory
import com.finaxis.platform.notifications.application.port.outbound.email.EmailDeliveryException
import com.finaxis.platform.notifications.application.port.outbound.email.EmailDeliveryReceipt
import com.finaxis.platform.notifications.application.port.outbound.email.EmailGateway
import com.finaxis.platform.notifications.application.port.outbound.email.EmailMessage
import org.springframework.dao.DataAccessResourceFailureException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SendWelcomeEmailJobRequestHandlerTests {
    private val userId = uuidV7()
    private val organisationId = uuidV7()
    private val clock = Clock.fixed(Instant.parse("2026-07-14T12:00:00Z"), ZoneOffset.UTC)
    private val audits = CapturingAudits()
    private val auditService = AuditService(audits, clock)
    private val recipientDirectory =
        WelcomeEmailRecipientDirectory { _, _ ->
            WelcomeEmailRecipient("member@example.test", "Ada Lovelace", "Acme Bank")
        }

    private val attempts = ThreadLocalJobAttempts()

    private fun handler(
        gateway: EmailGateway,
        stepGuard: JobStepGuard = InMemoryJobStepGuard(),
    ) = SendWelcomeEmailJobRequestHandler(
        recipientDirectory,
        gateway,
        stepGuard,
        auditService,
        attempts,
    )

    private fun request() = SendWelcomeEmailJobRequest(uuidV7(), userId, organisationId)

    @Test
    fun `sends the welcome email and audits success`() {
        val sentMessages = mutableListOf<EmailMessage>()
        val gateway =
            EmailGateway { message ->
                sentMessages.add(message)
                EmailDeliveryReceipt("msg-1")
            }

        handler(gateway).run(request())

        assertEquals(1, sentMessages.size)
        assertEquals("member@example.test", sentMessages.single().recipientEmail)
        val audit = audits.items.single()
        assertEquals("user.welcome_email", audit.action)
        assertEquals(AuditOutcome.SUCCESS, audit.outcome)
        assertEquals(SystemActor.ID.toString(), audit.actorId)
        assertEquals(userId.toString(), audit.subjectUserId)
    }

    @Test
    fun `permanent failure audits failure and throws a message-free rejection`() {
        val gateway =
            EmailGateway {
                throw EmailDeliveryException(
                    IntegrationFailureKind.REJECTED,
                    "bad address $SENTINEL",
                    IllegalStateException("smtp rejected $SENTINEL"),
                )
            }

        val exception = assertFailsWith<JobFailureException> { handler(gateway).run(request()) }

        assertEquals(IntegrationFailureKind.REJECTED, exception.kind)
        assertNoSentinel(exception)
        assertNull(exception.cause)
        assertEquals(AuditOutcome.FAILURE, audits.items.single().outcome)
        assertEquals(userId.toString(), audits.items.single().subjectUserId)
    }

    @Test
    fun `retryable failure audits failure and throws a message-free retryable exception`() {
        val gateway =
            EmailGateway {
                throw EmailDeliveryException(
                    IntegrationFailureKind.UNAVAILABLE,
                    "smtp timeout for $SENTINEL",
                    IllegalStateException("connect $SENTINEL"),
                )
            }

        val exception = assertFailsWith<JobFailureException> { handler(gateway).run(request()) }

        assertTrue(exception.kind.retryable)
        assertNoSentinel(exception)
        assertNull(exception.cause)
        assertEquals(AuditOutcome.FAILURE, audits.items.single().outcome)
        assertEquals(userId.toString(), audits.items.single().subjectUserId)
    }

    @Test
    fun `retryable failure that holds an interruption keeps a message-free interruption cause`() {
        val gateway =
            EmailGateway {
                throw EmailDeliveryException(
                    IntegrationFailureKind.UNAVAILABLE,
                    "smtp interrupted for $SENTINEL",
                    IllegalStateException(
                        "wrapped $SENTINEL",
                        InterruptedException("stop $SENTINEL"),
                    ),
                )
            }

        val exception = assertFailsWith<JobFailureException> { handler(gateway).run(request()) }

        assertTrue(exception.kind.retryable)
        assertNoSentinel(exception)
        val cause = exception.cause
        assertTrue(cause is InterruptedException, "JobRunr must still see the interruption")
        assertNull(cause.message)
        assertNull(cause.cause)
    }

    @Test
    fun `missing recipient audits failure and is rejected`() {
        val missingRecipientDirectory = WelcomeEmailRecipientDirectory { _, _ -> null }
        val gateway = EmailGateway { EmailDeliveryReceipt("msg-1") }
        val handler =
            SendWelcomeEmailJobRequestHandler(
                missingRecipientDirectory,
                gateway,
                InMemoryJobStepGuard(),
                auditService,
                attempts,
            )

        val exception = assertFailsWith<JobFailureException> { handler.run(request()) }

        assertEquals(IntegrationFailureKind.REJECTED, exception.kind)
        assertEquals(AuditOutcome.FAILURE, audits.items.single().outcome)
    }

    @Test
    fun `a failing recipient lookup is retried without its message or cause`() {
        val failingDirectory =
            WelcomeEmailRecipientDirectory { _, _ ->
                throw DataAccessResourceFailureException(
                    "could not read $SENTINEL",
                    IllegalStateException("connection for $SENTINEL"),
                )
            }
        val handler =
            SendWelcomeEmailJobRequestHandler(
                failingDirectory,
                EmailGateway { EmailDeliveryReceipt("msg-1") },
                InMemoryJobStepGuard(),
                auditService,
                attempts,
            )

        val exception = assertFailsWith<JobFailureException> { handler.run(request()) }

        assertTrue(exception.kind.retryable)
        assertEquals("DataAccessResourceFailureException", exception.message)
        assertNoSentinel(exception)
        assertNull(exception.cause)
    }

    @Test
    fun `an unrelated IllegalStateException is retried and not treated as a missing recipient`() {
        val failingDirectory =
            WelcomeEmailRecipientDirectory { _, _ -> error("row state for $SENTINEL") }
        val handler =
            SendWelcomeEmailJobRequestHandler(
                failingDirectory,
                EmailGateway { EmailDeliveryReceipt("msg-1") },
                InMemoryJobStepGuard(),
                auditService,
                attempts,
            )

        val exception = assertFailsWith<JobFailureException> { handler.run(request()) }

        assertTrue(exception.kind.retryable)
        assertEquals("IllegalStateException", exception.message)
        assertNoSentinel(exception)
        assertNull(exception.cause)
    }

    @Test
    fun `a failing audit write after the send is retried without its message and sends once`() {
        val sentMessages = mutableListOf<EmailMessage>()
        val gateway =
            EmailGateway { message ->
                sentMessages.add(message)
                EmailDeliveryReceipt("msg-1")
            }
        val stepGuard = InMemoryJobStepGuard()
        val failingAudits =
            AuditEventRepository {
                throw DataAccessResourceFailureException(
                    "insert for $SENTINEL",
                )
            }
        val handler =
            SendWelcomeEmailJobRequestHandler(
                recipientDirectory,
                gateway,
                stepGuard,
                AuditService(failingAudits, clock),
                attempts,
            )

        val exception = assertFailsWith<JobFailureException> { handler.run(request()) }
        assertFailsWith<JobFailureException> { handler.run(request()) }

        assertTrue(exception.kind.retryable)
        assertEquals("DataAccessResourceFailureException", exception.message)
        assertNoSentinel(exception)
        assertNull(exception.cause)
        assertEquals(1, sentMessages.size)
    }

    @Test
    fun `an unclassified gateway failure is retried without its message`() {
        val gateway = EmailGateway { throw IllegalArgumentException("template for $SENTINEL") }

        val exception = assertFailsWith<JobFailureException> { handler(gateway).run(request()) }

        assertTrue(exception.kind.retryable)
        assertEquals("IllegalArgumentException", exception.message)
        assertNoSentinel(exception)
        assertNull(exception.cause)
    }

    @Test
    fun `retrying an already-completed step does not send a second email`() {
        val sentMessages = mutableListOf<EmailMessage>()
        val gateway =
            EmailGateway { message ->
                sentMessages.add(message)
                EmailDeliveryReceipt("msg-1")
            }
        val stepGuard = InMemoryJobStepGuard()

        handler(gateway, stepGuard).run(request())
        handler(gateway, stepGuard).run(request())

        assertEquals(1, sentMessages.size)
    }

    /** Fails if [SENTINEL] appears in the message of the throwable or of any cause below it. */
    private fun assertNoSentinel(thrown: Throwable) {
        generateSequence(thrown) { it.cause }.take(MAX_CHAIN).forEach {
            assertFalse(it.message.orEmpty().contains(SENTINEL), "leaked in ${it.javaClass.name}")
        }
    }

    private companion object {
        const val SENTINEL = "leak-victim@example.test"
        const val MAX_CHAIN = 20
    }
}

private class InMemoryJobStepGuard : JobStepGuard {
    private val completedSteps = mutableSetOf<String>()

    override fun runOnce(
        step: String,
        action: () -> Unit,
    ) {
        if (step in completedSteps) return
        // As JobRunr's: a step that failed runs again.
        action()
        completedSteps += step
    }
}

private class CapturingAudits : AuditEventRepository {
    val items = mutableListOf<AuditEvent>()

    override fun save(event: AuditEvent) {
        items.add(event)
    }
}
