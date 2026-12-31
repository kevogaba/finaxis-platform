package com.finaxis.platform.notifications.application.dispatch

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.integration.IntegrationFailureKind
import com.finaxis.platform.common.jobs.JobAttempt
import com.finaxis.platform.common.jobs.JobFailureException
import com.finaxis.platform.common.jobs.JobStepGuard
import com.finaxis.platform.common.messaging.MessageWords
import com.finaxis.platform.common.messaging.MessageWordsQuery
import com.finaxis.platform.common.messaging.OneTimeValues
import com.finaxis.platform.common.messaging.OneTimeValuesQuery
import com.finaxis.platform.common.messaging.Recipient
import com.finaxis.platform.common.messaging.RecipientDirectory
import com.finaxis.platform.common.messaging.RecipientKind
import com.finaxis.platform.notifications.adapter.inbound.outbox.SendMemberMessageJobRequest
import com.finaxis.platform.notifications.adapter.inbound.outbox.SendMemberMessageJobRequestHandler
import com.finaxis.platform.notifications.application.port.outbound.email.EmailGateway
import com.finaxis.platform.notifications.application.port.outbound.sms.SmsDeliveryException
import com.finaxis.platform.notifications.application.port.outbound.sms.SmsGateway
import com.finaxis.platform.notifications.application.port.outbound.sms.SmsReceipt
import com.finaxis.platform.notifications.application.template.NotificationTemplate
import com.finaxis.platform.notifications.application.template.NotificationTemplateResolver
import com.finaxis.platform.notifications.domain.NotificationChannel
import com.finaxis.platform.notifications.domain.NotificationEvent
import com.finaxis.platform.snapshot
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.slf4j.LoggerFactory
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** A failed send is retried, then stops with a recorded status, and nothing personal leaks. */
class SendMemberMessageFailureTests {
    private val organisationId = uuidV7()
    private val dispatchId = uuidV7()
    private val outcomes = mutableListOf<DispatchOutcome>()
    private var status = DispatchStatus.PENDING
    private var failNextWrite = false
    private var channelOn = true
    private var channel = NotificationChannel.SMS
    private val completedSteps = mutableSetOf<String>()
    private var attempt = JobAttempt(number = 1, last = false)
    private var recordedTemplate: java.util.UUID? = null
    private val subject = uuidV7()

    private val store =
        object : NotificationDispatchStore {
            override fun insertIfAbsent(dispatch: NewDispatch) = null

            override fun find(
                organisationId: java.util.UUID,
                dispatchId: java.util.UUID,
            ) = NotificationDispatch(
                NotificationEvent.MEMBER_ADMITTED.code,
                channel,
                RecipientKind.MEMBER,
                uuidV7(),
                status,
                subject,
            )

            override fun sending(
                organisationId: java.util.UUID,
                dispatchId: java.util.UUID,
                templateId: java.util.UUID,
                language: String,
            ) {
                recordedTemplate = templateId
            }

            override fun record(
                organisationId: java.util.UUID,
                dispatchId: java.util.UUID,
                outcome: DispatchOutcome,
            ) {
                if (failNextWrite) {
                    failNextWrite = false
                    error("database down")
                }
                outcomes += outcome
                status = outcome.status
            }

            override fun societyName(organisationId: java.util.UUID) = "Umoja"
        }
    private val template =
        NotificationTemplate(
            id = uuidV7(),
            organisationId = null,
            eventCode = NotificationEvent.MEMBER_ADMITTED.code,
            channel = NotificationChannel.SMS,
            language = "en",
            subject = null,
            body = "$SECRET_TEXT {member_name}",
            active = true,
            rowVersion = 0,
            updatedAt = Instant.EPOCH,
        )
    private val resolver =
        mock<NotificationTemplateResolver> {
            on { resolve(any(), any(), any(), anyOrNull()) } doReturn template
        }
    private val directory =
        RecipientDirectory { query ->
            assertEquals(subject, query.subjectId)
            Recipient("en", mapOf("member_name" to "Asha"), PHONE, null)
        }
    private val sms = mock<SmsGateway>()
    private val email = mock<EmailGateway>()
    private val audit = mock<AuditService>()
    private val handler =
        SendMemberMessageJobRequestHandler(
            MemberMessageSender(store, directory, resolver, sms, email, emptyList(), listOf()) {
                channelOn
            },
            JobStepGuard { step, action ->
                if (step !in completedSteps) {
                    action()
                    completedSteps += step
                }
            },
            audit,
        ) { attempt }

    @Test
    fun `it stays pending while retries remain and fails when they end`() {
        whenever(sms.send(any())) doThrow
            SmsDeliveryException(IntegrationFailureKind.UNAVAILABLE, "down $PHONE")
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        root.addAppender(appender)
        val failure =
            try {
                assertFailsWith<JobFailureException> { run() }
                attempt = JobAttempt(number = 21, last = true)
                assertFailsWith<JobFailureException> { run() }
            } finally {
                root.detachAppender(appender)
            }

        assertEquals(
            listOf(DispatchStatus.PENDING, DispatchStatus.FAILED),
            outcomes.map { it.status },
        )
        assertEquals(listOf("UNAVAILABLE", "UNAVAILABLE"), outcomes.map { it.failureCode })
        val written =
            appender.snapshot().joinToString { it.formattedMessage } + failure.message
        assertFalse(PHONE in written)
        assertFalse(SECRET_TEXT in written)
    }

    @Test
    fun `a rejected request fails at once`() {
        whenever(sms.send(any())) doThrow
            SmsDeliveryException(IntegrationFailureKind.REJECTED, "bad number")

        assertFailsWith<JobFailureException> { run() }

        assertEquals(DispatchStatus.FAILED, outcomes.single().status)
    }

    @Test
    fun `a sent message is not sent again`() {
        whenever(sms.send(any())) doReturn SmsReceipt("ref-1")

        run()
        run()

        verify(sms, times(1)).send(any())
        assertEquals(DispatchStatus.SENT, outcomes.single().status)
        assertEquals(template.id, recordedTemplate)
        assertEquals("ref-1", outcomes.single().providerReference)
    }

    @Test
    fun `a retry after the send succeeded writes SENT and sends nothing`() {
        whenever(sms.send(any())) doReturn SmsReceipt("ref-1")
        failNextWrite = true

        assertFailsWith<JobFailureException> { run() }
        // The template changes before the retry: what was sent stays on record.
        whenever(resolver.resolve(any(), any(), any(), anyOrNull())) doReturn
            template.copy(id = uuidV7())
        run()

        verify(sms, times(1)).send(any())
        assertEquals(DispatchStatus.SENT, status)
        assertEquals(template.id, recordedTemplate)
        assertNull(outcomes.last().providerReference)
    }

    @Test
    fun `a channel that is off is skipped at once`() {
        channelOn = false

        NotificationChannel.entries.forEach {
            channel = it
            status = DispatchStatus.PENDING
            run()
        }

        assertEquals(
            List(2) { DispatchStatus.SKIPPED to "CHANNEL_OFF" },
            outcomes.map { it.status to it.failureCode },
        )
        verifyNoInteractions(sms, email)
    }

    @Test
    fun `a secret is made with each send attempt, and none once no longer wanted`() {
        var minted = 0
        var wanted = true
        val secret =
            object : OneTimeValues {
                override val eventCode = NotificationEvent.MEMBER_ADMITTED.code
                override val placeholders = setOf("code")

                override fun mint(query: OneTimeValuesQuery): Map<String, String>? {
                    assertEquals(subject, query.subjectId)
                    return if (wanted) mapOf("code" to "00000${++minted}") else null
                }
            }
        whenever(resolver.resolve(any(), any(), any(), anyOrNull())) doReturn
            template.copy(body = "{code}")
        val sent = mutableListOf<String>()
        val gateway =
            SmsGateway {
                sent += it.text
                if (sent.size == 1) {
                    throw SmsDeliveryException(IntegrationFailureKind.UNAVAILABLE, "down")
                }
                SmsReceipt(null)
            }
        val sender =
            MemberMessageSender(
                store,
                directory,
                resolver,
                gateway,
                email,
                listOf(secret),
                listOf(),
            ) { true }
        val steps =
            JobStepGuard { step, action ->
                if (step !in completedSteps) {
                    action()
                    completedSteps += step
                }
            }

        assertFailsWith<SmsDeliveryException> { sender.send(organisationId, dispatchId, steps) }
        sender.send(organisationId, dispatchId, steps)

        assertEquals(listOf("000001", "000002"), sent)

        wanted = false
        completedSteps.clear()
        status = DispatchStatus.PENDING
        sender.send(organisationId, dispatchId, steps)

        assertEquals(2, sent.size)
        assertEquals(DispatchStatus.SKIPPED, status)
        assertEquals("SUPERSEDED", outcomes.last().failureCode)
    }

    @Test
    fun `an event's words come in the language of its template, and none skips the message`() {
        var wanted = true
        val words =
            object : MessageWords {
                override val eventCode = NotificationEvent.MEMBER_ADMITTED.code
                override val placeholders = setOf("reason")

                override fun of(query: MessageWordsQuery): Map<String, String>? {
                    assertEquals(subject, query.subjectId)
                    return if (wanted) mapOf("reason" to "in ${query.language}") else null
                }
            }
        whenever(resolver.resolve(any(), any(), any(), anyOrNull())) doReturn
            template.copy(body = "{reason}", language = "sw")
        val sent = mutableListOf<String>()
        val gateway =
            SmsGateway {
                sent += it.text
                SmsReceipt(null)
            }
        val sender =
            MemberMessageSender(
                store,
                directory,
                resolver,
                gateway,
                email,
                emptyList(),
                listOf(words),
            ) { true }
        val steps = JobStepGuard { _, action -> action() }

        sender.send(organisationId, dispatchId, steps)
        assertEquals(listOf("in sw"), sent)

        wanted = false
        status = DispatchStatus.PENDING
        sender.send(organisationId, dispatchId, steps)
        assertEquals(1, sent.size)
        assertEquals("SUPERSEDED", outcomes.last().failureCode)
    }

    private fun run() = handler.run(SendMemberMessageJobRequest(organisationId, dispatchId))

    private companion object {
        const val PHONE = "+255700000009"
        const val SECRET_TEXT = "SecretMessageText"
    }
}
